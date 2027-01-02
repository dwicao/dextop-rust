//! Minimal pure-Rust BEP-5 KRPC BitTorrent DHT client (inspired by
//! `equalitie/btdht`, Apache-2.0).
//!
//! Resolves trackerless magnet links into peer `(IPv4, port)` tuples over
//! `std::net::UdpSocket` with zero async/external dependencies, bounded hops,
//! and strict timeouts.

use crate::torrent::{bencode_parse, BencodeValue};
use std::collections::HashSet;
use std::net::{Ipv4Addr, SocketAddr, ToSocketAddrs, UdpSocket};
use std::time::{Duration, Instant};

pub const BOOTSTRAP_NODES: &[&str] = &[
    "router.bittorrent.com:6881",
    "dht.transmissionbt.com:6881",
    "router.utorrent.com:6881",
    "dht.aelitis.com:6881",
];

const MAX_NODES_VISITED: usize = 48;
const MAX_PEERS: usize = 80;
const MAX_PACKET: usize = 4096;

/// Encode a minimal BEP-5 `get_peers` KRPC bencode query.
pub fn encode_get_peers(tx_id: &[u8], node_id: &[u8; 20], info_hash: &[u8; 20]) -> Vec<u8> {
    let mut out = Vec::with_capacity(96);
    out.extend_from_slice(b"d1:ad2:id20:");
    out.extend_from_slice(node_id);
    out.extend_from_slice(b"9:info_hash20:");
    out.extend_from_slice(info_hash);
    out.extend_from_slice(b"e1:q9:get_peers1:t");
    out.extend_from_slice(tx_id.len().to_string().as_bytes());
    out.push(b':');
    out.extend_from_slice(tx_id);
    out.extend_from_slice(b"1:y1:qe");
    out
}

/// Parse compact IPv4 node info (26 bytes each: 20B node_id + 4B IP + 2B port).
pub fn parse_compact_nodes(bytes: &[u8]) -> Vec<SocketAddr> {
    bytes
        .chunks_exact(26)
        .filter_map(|c| {
            let ip = Ipv4Addr::new(c[20], c[21], c[22], c[23]);
            let port = u16::from_be_bytes([c[24], c[25]]);
            (port > 0 && !ip.is_unspecified()).then_some(SocketAddr::from((ip, port)))
        })
        .collect()
}

/// Parse compact IPv4 peer info (6 bytes each: 4B IP + 2B port).
pub fn parse_compact_peers(bytes: &[u8]) -> Vec<(String, u16)> {
    bytes
        .chunks_exact(6)
        .filter_map(|c| {
            let ip = Ipv4Addr::new(c[0], c[1], c[2], c[3]);
            let port = u16::from_be_bytes([c[4], c[5]]);
            (port > 0 && !ip.is_unspecified()).then_some((ip.to_string(), port))
        })
        .collect()
}

/// Decode a KRPC response packet into `(peers, closer_nodes)`.
pub fn decode_krpc_response(packet: &[u8]) -> (Vec<(String, u16)>, Vec<SocketAddr>) {
    let mut peers = Vec::new();
    let mut nodes = Vec::new();
    let Ok(root) = bencode_parse(packet) else {
        return (peers, nodes);
    };
    let Some(r) = root.b_map("r") else {
        return (peers, nodes);
    };
    if let Some(values) = r.b_list("values") {
        for v in values {
            if let BencodeValue::Bytes(raw) = v {
                peers.extend(parse_compact_peers(raw));
            }
        }
    }
    if let Some(raw_nodes) = r.b_string("nodes") {
        nodes.extend(parse_compact_nodes(raw_nodes));
    }
    (peers, nodes)
}

fn make_node_id(info_hash: &[u8; 20]) -> [u8; 20] {
    let mut id = [0u8; 20];
    let digest = crate::sha256::sha256(info_hash);
    id.copy_from_slice(&digest[..20]);
    // Slightly perturb last byte so we don't collide with the target hash itself.
    id[19] ^= 0x5A;
    id
}

/// Perform a bounded iterative BEP-5 DHT `get_peers` lookup for a 20-byte infohash.
pub fn get_peers(info_hash: &[u8; 20], timeout: Duration) -> Result<Vec<(String, u16)>, String> {
    let sock = UdpSocket::bind("0.0.0.0:0").map_err(|e| format!("DHT bind failed: {e}"))?;
    let _ = sock.set_read_timeout(Some(Duration::from_millis(350)));
    let node_id = make_node_id(info_hash);
    let query = encode_get_peers(b"dx", &node_id, info_hash);

    let mut visited: HashSet<SocketAddr> = HashSet::new();
    let mut queue: Vec<SocketAddr> = Vec::new();
    for host in BOOTSTRAP_NODES {
        if let Ok(addrs) = host.to_socket_addrs() {
            for a in addrs {
                if a.is_ipv4() {
                    queue.push(a);
                    break;
                }
            }
        }
    }
    if queue.is_empty() {
        return Err("could not resolve DHT bootstrap nodes".to_string());
    }

    let deadline = Instant::now() + timeout;
    let mut found_peers: Vec<(String, u16)> = Vec::new();
    let mut seen_peers: HashSet<(String, u16)> = HashSet::new();
    let mut buf = [0u8; MAX_PACKET];

    while Instant::now() < deadline && found_peers.len() < MAX_PEERS {
        let mut sent = 0usize;
        while sent < 6 && visited.len() < MAX_NODES_VISITED {
            let Some(addr) = queue.pop() else { break };
            if !visited.insert(addr) {
                continue;
            }
            let _ = sock.send_to(&query, addr);
            sent += 1;
        }
        let mut got_any = false;
        while Instant::now() < deadline {
            match sock.recv_from(&mut buf) {
                Ok((n, _)) => {
                    got_any = true;
                    let (peers, closer) = decode_krpc_response(&buf[..n]);
                    for p in peers {
                        if seen_peers.insert(p.clone()) && found_peers.len() < MAX_PEERS {
                            found_peers.push(p);
                        }
                    }
                    for n_addr in closer {
                        if !visited.contains(&n_addr) && queue.len() < 128 {
                            queue.push(n_addr);
                        }
                    }
                }
                Err(_) => break,
            }
        }
        if !got_any && queue.is_empty() {
            break;
        }
        if sent == 0 && !got_any {
            break;
        }
    }
    Ok(found_peers)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encodes_query_and_parses_compact_nodes_and_peers() {
        let nid = [1u8; 20];
        let ih = [2u8; 20];
        let q = encode_get_peers(b"aa", &nid, &ih);
        assert!(q.windows(9).any(|w| w == b"get_peers"));
        assert!(q.windows(9).any(|w| w == b"info_hash"));

        let mut node = [0u8; 26];
        node[20..24].copy_from_slice(&[192, 0, 2, 10]);
        node[24..26].copy_from_slice(&6881u16.to_be_bytes());
        assert_eq!(
            parse_compact_nodes(&node),
            vec![SocketAddr::from((Ipv4Addr::new(192, 0, 2, 10), 6881))]
        );

        let peer = [198, 51, 100, 7, 0x1A, 0xE1]; // 6881
        assert_eq!(
            parse_compact_peers(&peer),
            vec![("198.51.100.7".to_string(), 6881)]
        );
    }
}

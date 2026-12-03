//! Cache compactado com zlib e TTL (conversão leve de `CacheDatabase` do BrazucaPlay, sem SQLite C).
//!
//! Mantém os valores comprimidos em memória com teto rígido de entradas e bytes (adequado para
//! TV Boxes com 1 GB de RAM) e permite persistência opcional em diretório de cache local.

use std::collections::HashMap;
use std::fs;
use std::io::{Read, Write};
use std::path::PathBuf;
use std::sync::RwLock;
use std::time::{SystemTime, UNIX_EPOCH};

use flate2::read::ZlibDecoder;
use flate2::write::ZlibEncoder;
use flate2::Compression;

const DEFAULT_MAX_ENTRIES: usize = 256;
const DEFAULT_MAX_BYTES: usize = 2 * 1024 * 1024; // 2 MB comprimidos

#[derive(Clone)]
struct CachedBlob {
    expires_at: u64,
    compressed: Vec<u8>,
}

pub struct CompressedCache {
    entries: RwLock<HashMap<String, CachedBlob>>,
    disk_dir: Option<PathBuf>,
    max_entries: usize,
    max_bytes: usize,
}

impl Default for CompressedCache {
    fn default() -> Self {
        Self::in_memory(DEFAULT_MAX_ENTRIES, DEFAULT_MAX_BYTES)
    }
}

impl CompressedCache {
    pub fn in_memory(max_entries: usize, max_bytes: usize) -> Self {
        Self {
            entries: RwLock::new(HashMap::new()),
            disk_dir: None,
            max_entries: max_entries.max(8),
            max_bytes: max_bytes.max(64 * 1024),
        }
    }

    pub fn with_disk(dir: PathBuf, max_entries: usize, max_bytes: usize) -> Self {
        let _ = fs::create_dir_all(&dir);
        Self {
            entries: RwLock::new(HashMap::new()),
            disk_dir: Some(dir),
            max_entries: max_entries.max(8),
            max_bytes: max_bytes.max(64 * 1024),
        }
    }

    /// Armazena `value` compactado com zlib e expiração `ttl_secs`.
    pub fn put(&self, key: &str, value: &[u8], ttl_secs: u64) -> bool {
        let Ok(compressed) = compress_zlib(value) else {
            return false;
        };
        if compressed.len() > self.max_bytes / 2 {
            return false;
        }
        let expires_at = now_secs().saturating_add(ttl_secs);

        if let Some(ref dir) = self.disk_dir {
            let path = dir.join(file_name_for_key(key));
            let mut file_bytes = Vec::with_capacity(8 + compressed.len());
            file_bytes.extend_from_slice(&expires_at.to_be_bytes());
            file_bytes.extend_from_slice(&compressed);
            let _ = fs::write(path, file_bytes);
        }

        if let Ok(mut map) = self.entries.write() {
            let now = now_secs();
            map.retain(|_, v| v.expires_at > now);

            let mut total_bytes: usize = map.values().map(|v| v.compressed.len()).sum();
            while map.len() >= self.max_entries || total_bytes + compressed.len() > self.max_bytes {
                // Evicta a entrada que expira mais cedo.
                let oldest_key = map
                    .iter()
                    .min_by_key(|(_, v)| v.expires_at)
                    .map(|(k, _)| k.clone());
                match oldest_key {
                    Some(k) => {
                        if let Some(removed) = map.remove(&k) {
                            total_bytes = total_bytes.saturating_sub(removed.compressed.len());
                        }
                    }
                    None => break,
                }
            }

            map.insert(
                key.to_string(),
                CachedBlob {
                    expires_at,
                    compressed,
                },
            );
        }
        true
    }

    /// Recupera e descomprime o valor se ainda não expirou.
    pub fn get(&self, key: &str) -> Option<Vec<u8>> {
        let now = now_secs();
        if let Ok(map) = self.entries.read() {
            if let Some(entry) = map.get(key) {
                if entry.expires_at > now {
                    return decompress_zlib(&entry.compressed).ok();
                }
            }
        }

        // Fallback para disco, se habilitado.
        if let Some(ref dir) = self.disk_dir {
            let path = dir.join(file_name_for_key(key));
            if let Ok(bytes) = fs::read(&path) {
                if bytes.len() > 8 {
                    let expires_at = u64::from_be_bytes(bytes[..8].try_into().ok()?);
                    if expires_at > now {
                        let compressed = bytes[8..].to_vec();
                        if let Ok(raw) = decompress_zlib(&compressed) {
                            if let Ok(mut map) = self.entries.write() {
                                if map.len() < self.max_entries {
                                    map.insert(
                                        key.to_string(),
                                        CachedBlob {
                                            expires_at,
                                            compressed,
                                        },
                                    );
                                }
                            }
                            return Some(raw);
                        }
                    } else {
                        let _ = fs::remove_file(&path);
                    }
                }
            }
        }
        None
    }

    pub fn remove(&self, key: &str) {
        if let Ok(mut map) = self.entries.write() {
            map.remove(key);
        }
        if let Some(ref dir) = self.disk_dir {
            let _ = fs::remove_file(dir.join(file_name_for_key(key)));
        }
    }

    /// Remove entradas expiradas da memória e do disco.
    pub fn cleanup(&self) -> usize {
        let now = now_secs();
        let mut removed = 0usize;
        if let Ok(mut map) = self.entries.write() {
            let before = map.len();
            map.retain(|_, v| v.expires_at > now);
            removed += before - map.len();
        }
        if let Some(ref dir) = self.disk_dir {
            if let Ok(entries) = fs::read_dir(dir) {
                for entry in entries.flatten() {
                    let path = entry.path();
                    if let Ok(bytes) = fs::read(&path) {
                        let expired = bytes.len() <= 8
                            || u64::from_be_bytes(bytes[..8].try_into().unwrap_or([0; 8])) <= now;
                        if expired && fs::remove_file(&path).is_ok() {
                            removed += 1;
                        }
                    }
                }
            }
        }
        removed
    }

    /// Solta o cache em memória (chamado em `onTrimMemory`).
    pub fn clear_memory(&self) {
        if let Ok(mut map) = self.entries.write() {
            map.clear();
        }
    }
}

pub fn compress_zlib(data: &[u8]) -> std::io::Result<Vec<u8>> {
    let mut encoder = ZlibEncoder::new(Vec::new(), Compression::fast());
    encoder.write_all(data)?;
    encoder.finish()
}

pub fn decompress_zlib(data: &[u8]) -> std::io::Result<Vec<u8>> {
    let mut decoder = ZlibDecoder::new(data);
    let mut out = Vec::new();
    decoder.read_to_end(&mut out)?;
    Ok(out)
}

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn file_name_for_key(key: &str) -> String {
    // Dois hashes FNV-1a de 64 bits com seeds diferentes -> 32 hex chars sem dependência externa.
    let mut h1: u64 = 0xcbf29ce484222325;
    let mut h2: u64 = 0x84222325cbf29ce4;
    for &b in key.as_bytes() {
        h1 ^= b as u64;
        h1 = h1.wrapping_mul(0x100000001b3);
        h2 ^= (b ^ 0x5a) as u64;
        h2 = h2.wrapping_mul(0x100000001b3);
    }
    format!("{h1:016x}{h2:016x}.zcache")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compresses_stores_and_expires() {
        let cache = CompressedCache::default();
        let payload = b"conteudo repetitivo ".repeat(50);
        assert!(cache.put("k1", &payload, 60));
        assert_eq!(cache.get("k1").as_deref(), Some(payload.as_slice()));

        assert!(cache.put("expired", b"abc", 0));
        assert_eq!(cache.get("expired"), None);
    }
}

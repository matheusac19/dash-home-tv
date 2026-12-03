//! `dash-engine`: núcleo nativo em Rust para o **DashHomeTV**, convertendo e otimizando
//! as funcionalidades técnicas do repositório `skyrisk/brazucaplay`:
//! - `dns`: resolução DNS UDP direta (1.1.1.1 / 8.8.8.8 / 9.9.9.9) com cache TTL.
//! - `hls_proxy`: proxy HLS local resiliente com rewrite de `.m3u8` / `#EXT-X-KEY`, ring-buffer e retry.
//! - `stream_utils`: conversão `.ts` → `/live/...m3u8`, headers `url|K=V` e URLs relativas.
//! - `pluto`: criação de sessão na API pública do Pluto TV.
//! - `epg`: motor de EPG em streaming + heurística de casamento de canais brasileiros.
//! - `text`: normalização sem acentos, limpeza de títulos, entidades HTML e ordenação natural.
//! - `cache`: cache compactado com zlib (pure Rust) e TTL.
//! - `js_deobf`: desofuscadores P.A.C.K.E.R., H.U.N.T.E.R. e `String.fromCharCode`.

pub mod cache;
pub mod dns;
pub mod epg;
pub mod hls_proxy;
pub mod http_client;
pub mod js_deobf;
pub mod pluto;
pub mod secure;
pub mod stream_utils;
pub mod text;

#[cfg(feature = "jni")]
pub mod jni_bridge;

use std::sync::{Arc, Mutex, OnceLock, PoisonError};

use cache::CompressedCache;
use dns::DnsResolver;
use epg::EpgStore;
use hls_proxy::HlsProxyServer;

/// Estado compartilhado do motor nativo (inicializado sob demanda, com teto rígido de RAM).
pub struct EngineState {
    pub dns: Arc<DnsResolver>,
    pub epg: EpgStore,
    pub cache: CompressedCache,
    proxy: Mutex<Option<HlsProxyServer>>,
}

impl EngineState {
    fn new() -> Self {
        Self {
            dns: Arc::new(DnsResolver::default()),
            epg: EpgStore::new(),
            cache: CompressedCache::default(),
            proxy: Mutex::new(None),
        }
    }

    /// Inicia o proxy HLS local se ainda não estiver rodando e devolve a porta.
    pub fn start_proxy(&self) -> std::io::Result<u16> {
        let mut guard = self.proxy.lock().unwrap_or_else(PoisonError::into_inner);
        if let Some(ref srv) = *guard {
            return Ok(srv.port());
        }
        let srv = HlsProxyServer::start(Arc::clone(&self.dns))?;
        let port = srv.port();
        *guard = Some(srv);
        Ok(port)
    }

    /// Encerra o proxy HLS local e libera os buffers.
    pub fn stop_proxy(&self) {
        let srv = self.proxy.lock().unwrap_or_else(PoisonError::into_inner).take();
        if let Some(srv) = srv {
            srv.stop();
        }
    }

    /// Garante que o proxy esteja ativo e retorna a URL local `http://127.0.0.1:<porta>/?url=...`.
    pub fn wrap_proxy_url(&self, target_url: &str) -> Option<String> {
        let mut guard = self.proxy.lock().unwrap_or_else(PoisonError::into_inner);
        if guard.is_none() {
            *guard = HlsProxyServer::start(Arc::clone(&self.dns)).ok();
        }
        guard.as_ref().map(|srv| srv.wrap_url(target_url))
    }

    /// Libera caches em memória sob pressão de RAM (`onTrimMemory`).
    pub fn trim_memory(&self) {
        self.cache.clear_memory();
        self.dns.clear_cache();
        let guard = self.proxy.lock().unwrap_or_else(PoisonError::into_inner);
        if let Some(ref srv) = *guard {
            srv.clear_cache();
        }
    }
}

static ENGINE: OnceLock<EngineState> = OnceLock::new();

pub fn global_engine() -> &'static EngineState {
    ENGINE.get_or_init(EngineState::new)
}

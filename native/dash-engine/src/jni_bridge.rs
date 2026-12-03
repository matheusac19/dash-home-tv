//! Ponte JNI para `com.dashhome.tv.core.engine.NativeEngine`.
//!
//! Compilada com `--features jni` (build Android). Todas as funções capturam erros sem dar panic
//! na fronteira FFI e nunca escrevem URLs, tokens ou cabeçalhos em log.

#![cfg(feature = "jni")]

use std::collections::HashSet;

use jni::objects::{JClass, JObjectArray, JString};
use jni::sys::{jboolean, jint, jlong, jobjectArray, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

use crate::{epg, global_engine, js_deobf, pluto, stream_utils, text};

/// Panic dentro do Rust não atravessa para a JVM (seria comportamento indefinido) nem fecha o
/// app: vira o valor "sem resultado" da função, que o Kotlin já trata como falha.
fn guard<T>(fallback: T, f: impl FnOnce() -> T) -> T {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)).unwrap_or(fallback)
}

fn read_jstring(env: &mut JNIEnv, s: JString) -> Option<String> {
    if s.is_null() {
        return None;
    }
    env.get_string(&s).ok().map(|js| js.into())
}

fn to_jstring(env: &JNIEnv, val: &str) -> jstring {
    env.new_string(val)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

// ---------- DNS ----------

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeResolveDns(
    mut env: JNIEnv,
    _class: JClass,
    host: JString,
) -> jobjectArray {
    guard(std::ptr::null_mut(), || {
        let Some(host_str) = read_jstring(&mut env, host) else {
            return std::ptr::null_mut();
        };
        let Some(ips) = global_engine().dns.resolve(&host_str) else {
            return std::ptr::null_mut();
        };
        let Ok(str_class) = env.find_class("java/lang/String") else {
            return std::ptr::null_mut();
        };
        let Ok(arr) = env.new_object_array(ips.len() as i32, str_class, JString::default()) else {
            return std::ptr::null_mut();
        };
        for (idx, ip) in ips.iter().enumerate() {
            if let Ok(js) = env.new_string(ip.to_string()) {
                let _ = env.set_object_array_element(&arr, idx as i32, js);
            }
        }
        arr.into_raw()
    })
}

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeSetDnsServers(
    mut env: JNIEnv,
    _class: JClass,
    servers_csv: JString,
) {
    guard((), || {
        let Some(csv) = read_jstring(&mut env, servers_csv) else {
            return;
        };
        let servers: Vec<String> = csv
            .split(',')
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .collect();
        global_engine().dns.set_servers(servers);
    })
}

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeClearDnsCache(
    _env: JNIEnv,
    _class: JClass,
) {
    guard((), || {
        global_engine().dns.clear_cache();
    })
}

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeSetDnsOverHttps(
    _env: JNIEnv,
    _class: JClass,
    enabled: jboolean,
) {
    guard((), || {
        global_engine().dns.set_doh(enabled != JNI_FALSE);
    })
}

// ---------- Proxy HLS ----------

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeStartProxy(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    guard(0, || {
        global_engine().start_proxy().map(|p| p as jint).unwrap_or(0)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeStopProxy(
    _env: JNIEnv,
    _class: JClass,
) {
    guard((), || {
        global_engine().stop_proxy();
    })
}

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeWrapProxyUrl(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let Some(url_str) = read_jstring(&mut env, url) else {
            return std::ptr::null_mut();
        };
        match global_engine().wrap_proxy_url(&url_str) {
            Some(wrapped) => to_jstring(&env, &wrapped),
            None => std::ptr::null_mut(),
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeTrimMemory(
    _env: JNIEnv,
    _class: JClass,
) {
    guard((), || {
        global_engine().trim_memory();
    })
}

// ---------- Stream Utils & Pluto TV ----------

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeConvertToM3u8(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let Some(u) = read_jstring(&mut env, url) else {
            return std::ptr::null_mut();
        };
        let converted = stream_utils::convert_to_m3u8(&u);
        to_jstring(&env, &converted)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeIsPlutoUrl(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
) -> jboolean {
    guard(JNI_FALSE, || {
        let Some(u) = read_jstring(&mut env, url) else {
            return JNI_FALSE;
        };
        if pluto::is_pluto_url(&u) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeResolvePlutoSession(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let Some(u) = read_jstring(&mut env, url) else {
            return std::ptr::null_mut();
        };
        match pluto::resolve_pluto_session(&u, &global_engine().dns) {
            Ok(resolved) => to_jstring(&env, &resolved),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeFetchPlutoM3u(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        match pluto::fetch_pluto_m3u(&global_engine().dns) {
            Ok(m3u) => to_jstring(&env, &m3u),
            Err(_) => std::ptr::null_mut(),
        }
    })
}

// ---------- EPG & Texto ----------

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeMatchBrEpgId(
    mut env: JNIEnv,
    _class: JClass,
    channel_name: JString,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let Some(name) = read_jstring(&mut env, channel_name) else {
            return std::ptr::null_mut();
        };
        match epg::match_br_epg_id(&name) {
            Some(id) => to_jstring(&env, id),
            None => std::ptr::null_mut(),
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeImportXmltv(
    mut env: JNIEnv,
    _class: JClass,
    xml_content: JString,
    window_start: jlong,
    window_end: jlong,
) -> jint {
    guard(0, || {
        let Some(xml) = read_jstring(&mut env, xml_content) else {
            return 0;
        };
        let count = global_engine().epg.import_xmltv(
            std::io::Cursor::new(xml),
            window_start,
            window_end,
            None,
        );
        count as jint
    })
}

/// Lê um `String[]` Java (null = sem filtro). Tamanho limitado para não estourar a memória.
fn read_string_array(env: &mut JNIEnv, arr: &JObjectArray, max: usize) -> Option<Vec<String>> {
    if arr.is_null() {
        return None;
    }
    let len = env.get_array_length(arr).ok()?.max(0) as usize;
    let mut out = Vec::with_capacity(len.min(max));
    for i in 0..len.min(max) {
        let Ok(obj) = env.get_object_array_element(arr, i as i32) else {
            continue;
        };
        let js = JString::from(obj);
        if !js.is_null() {
            if let Ok(s) = env.get_string(&js) {
                out.push(s.into());
            }
        }
        // Milhares de IDs: sem liberar, a tabela de referências locais da JVM estoura.
        let _ = env.delete_local_ref(js);
    }
    Some(out)
}

const MAX_EPG_IDS: usize = 50_000;

/// Baixa o XMLTV de `url` em streaming e troca o guia inteiro. Devolve quantos programas
/// entraram, ou -1 se o download falhou (o guia antigo fica).
#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeRefreshXmltv(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
    window_start: jlong,
    window_end: jlong,
    allowed_ids: JObjectArray,
) -> jint {
    guard(-1, || {
        let Some(url) = read_jstring(&mut env, url) else {
            return -1;
        };
        let allowed: Option<HashSet<String>> =
            read_string_array(&mut env, &allowed_ids, MAX_EPG_IDS).map(|v| v.into_iter().collect());
        let engine = global_engine();
        match epg::fetch_xmltv(&url, &engine.dns, window_start, window_end, allowed.as_ref(), epg::MAX_PROGRAMS) {
            Ok((map, total)) => {
                engine.epg.replace_all(map);
                total.min(i32::MAX as usize) as jint
            }
            Err(_) => -1,
        }
    })
}

/// Baixa a grade oficial da Pluto TV dos canais pedidos (`pluto.<id>`) e troca o guia inteiro.
#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeRefreshPlutoGuide(
    mut env: JNIEnv,
    _class: JClass,
    channel_ids: JObjectArray,
    start_epoch: jlong,
    hours: jint,
) -> jint {
    guard(-1, || {
        let ids = read_string_array(&mut env, &channel_ids, MAX_EPG_IDS).unwrap_or_default();
        let engine = global_engine();
        let hours = hours.clamp(1, 24) as u32;
        match pluto::fetch_pluto_guide(&engine.dns, &ids, start_epoch, hours, epg::MAX_PROGRAMS) {
            Ok((map, total)) => {
                engine.epg.replace_all(map);
                total.min(i32::MAX as usize) as jint
            }
            Err(_) => -1,
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeClearEpg(
    _env: JNIEnv,
    _class: JClass,
) {
    guard((), || global_engine().epg.clear())
}

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeGetNowNext(
    mut env: JNIEnv,
    _class: JClass,
    channel_id: JString,
    now_epoch: jlong,
) -> jobjectArray {
    guard(std::ptr::null_mut(), || {
        let Some(ch) = read_jstring(&mut env, channel_id) else {
            return std::ptr::null_mut();
        };
        let nn = global_engine().epg.now_and_next(&ch, now_epoch);
        let Ok(str_class) = env.find_class("java/lang/String") else {
            return std::ptr::null_mut();
        };
        // Retorna array de 6 strings: [nowTitle, nowDesc, nowStart, nowStop, nextTitle, nextStart]
        let Ok(arr) = env.new_object_array(6, str_class, JString::default()) else {
            return std::ptr::null_mut();
        };
        let fields: [Option<String>; 6] = [
            nn.now.as_ref().map(|p| p.title.clone()),
            nn.now
                .as_ref()
                .map(|p| epg::truncate_word_safe(&p.description, 190)),
            nn.now.as_ref().map(|p| p.start.to_string()),
            nn.now.as_ref().map(|p| p.stop.to_string()),
            nn.next.as_ref().map(|p| p.title.clone()),
            nn.next.as_ref().map(|p| p.start.to_string()),
        ];
        for (idx, val) in fields.into_iter().enumerate() {
            if let Some(s) = val {
                if let Ok(js) = env.new_string(s) {
                    let _ = env.set_object_array_element(&arr, idx as i32, js);
                }
            }
        }
        arr.into_raw()
    })
}

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeDecodeHtmlEntities(
    mut env: JNIEnv,
    _class: JClass,
    input: JString,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let Some(s) = read_jstring(&mut env, input) else {
            return std::ptr::null_mut();
        };
        to_jstring(&env, &text::decode_html_entities(&s))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeCleanTitle(
    mut env: JNIEnv,
    _class: JClass,
    input: JString,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let Some(s) = read_jstring(&mut env, input) else {
            return std::ptr::null_mut();
        };
        to_jstring(&env, &text::clean_title(&s))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeNaturalCompare(
    mut env: JNIEnv,
    _class: JClass,
    a: JString,
    b: JString,
) -> jint {
    guard(0, || {
        let a_str = read_jstring(&mut env, a).unwrap_or_default();
        let b_str = read_jstring(&mut env, b).unwrap_or_default();
        match text::natural_cmp(&a_str, &b_str) {
            std::cmp::Ordering::Less => -1,
            std::cmp::Ordering::Equal => 0,
            std::cmp::Ordering::Greater => 1,
        }
    })
}

// ---------- Cache compactado ----------

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeCachePut(
    mut env: JNIEnv,
    _class: JClass,
    key: JString,
    value: JString,
    ttl_secs: jlong,
) -> jboolean {
    guard(JNI_FALSE, || {
        let (Some(k), Some(v)) = (read_jstring(&mut env, key), read_jstring(&mut env, value)) else {
            return JNI_FALSE;
        };
        let ok = global_engine()
            .cache
            .put(&k, v.as_bytes(), ttl_secs.max(0) as u64);
        if ok { JNI_TRUE } else { JNI_FALSE }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeCacheGet(
    mut env: JNIEnv,
    _class: JClass,
    key: JString,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let Some(k) = read_jstring(&mut env, key) else {
            return std::ptr::null_mut();
        };
        match global_engine().cache.get(&k) {
            Some(bytes) => to_jstring(&env, &String::from_utf8_lossy(&bytes)),
            None => std::ptr::null_mut(),
        }
    })
}

// ---------- Desofuscadores JS ----------

#[no_mangle]
pub extern "system" fn Java_com_dashhome_tv_core_engine_NativeEngine_nativeDeobfuscateJs(
    mut env: JNIEnv,
    _class: JClass,
    source: JString,
) -> jstring {
    guard(std::ptr::null_mut(), || {
        let Some(src) = read_jstring(&mut env, source) else {
            return std::ptr::null_mut();
        };
        let out = if js_deobf::detect_packer(&src) {
            js_deobf::unpack_packer(&src).unwrap_or(src)
        } else if js_deobf::detect_hunter(&src) {
            js_deobf::unhunt_hunter(&src).unwrap_or(src)
        } else {
            js_deobf::decode_char_codes(&src)
        };
        to_jstring(&env, &out)
    })
}

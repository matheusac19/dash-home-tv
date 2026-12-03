# Mantém a ponte JNI do motor Rust intacta após otimização do R8 (release e medicao).
-keep class com.dashhome.tv.core.engine.NativeEngine {
    native <methods>;
}

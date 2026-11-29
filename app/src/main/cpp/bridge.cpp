#include "converter.h"
#include <jni.h>
#include <exception>

namespace {
class JavaString {
public:
    JavaString(JNIEnv* env, jstring value) : env(env), value(value), data(env->GetStringUTFChars(value, nullptr)) {}
    ~JavaString() { if (data) env->ReleaseStringUTFChars(value, data); }
    JNIEnv* env;
    jstring value;
    const char* data;
};
}

extern "C" JNIEXPORT void JNICALL
Java_io_echoreson_pqhdr_NativeConverter_convert(
    JNIEnv* env, jclass, jstring input, jstring output, jboolean preview,
    jfloat exposure, jint white, jint knee, jfloat stops, jint saturation, jint quality, jint gainScale,
    jboolean chroma422, jint decodeThreads) {
    const JavaString in(env, input), out(env, output);
    if (!in.data || !out.data) return;
    try {
        pq::convert(in.data, out.data, preview,
                    {exposure, white, knee, stops, saturation, quality, gainScale, chroma422 == JNI_TRUE, decodeThreads});
    } catch (const std::exception& e) {
        env->ThrowNew(env->FindClass("java/io/IOException"), e.what());
    } catch (...) {
        env->ThrowNew(env->FindClass("java/io/IOException"), "Native conversion failed");
    }
}

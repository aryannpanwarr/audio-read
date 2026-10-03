// Built by scripts/setup-kokoro.sh (not by Gradle). Native helpers for the Kokoro
// voice: a word-level espeak-ng phonemizer for the G2P's out-of-dictionary fallback.
//
// Mirrors how Python's phonemizer (and so misaki's EspeakFallback) calls
// espeak: IPA output, U+0361 as the tie character, voice en-us. Kotlin then
// maps the IPA onto misaki's symbols (EspeakFallback.kt).
#define _GNU_SOURCE // sched_setaffinity, cpu_set_t
#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <sched.h>
#include <stdlib.h>
#include <string.h>
#include <espeak-ng/speak_lib.h>

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static int ready = 0;

JNIEXPORT jboolean JNICALL
Java_com_audioreadnative_kokoro_EspeakNative_init(JNIEnv *env, jclass cls, jstring dataDir, jstring voice) {
    const char *dir = (*env)->GetStringUTFChars(env, dataDir, NULL);
    const char *v = (*env)->GetStringUTFChars(env, voice, NULL);
    pthread_mutex_lock(&lock);
    // espeak_Initialize takes the *parent* of espeak-ng-data.
    int ok = espeak_Initialize(AUDIO_OUTPUT_SYNCHRONOUS, 0, dir, 0) > 0 &&
             espeak_SetVoiceByName(v) == EE_OK;
    ready = ok;
    pthread_mutex_unlock(&lock);
    (*env)->ReleaseStringUTFChars(env, dataDir, dir);
    (*env)->ReleaseStringUTFChars(env, voice, v);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_audioreadnative_kokoro_EspeakNative_phonemize(JNIEnv *env, jclass cls, jstring text) {
    if (!ready) return NULL;
    const char *in = (*env)->GetStringUTFChars(env, text, NULL);
    size_t cap = 256, len = 0;
    char *out = malloc(cap);
    if (!out) {
        (*env)->ReleaseStringUTFChars(env, text, in);
        return NULL;
    }
    out[0] = '\0';
    pthread_mutex_lock(&lock); // espeak keeps global state
    const void *p = in;
    while (p) {
        const char *r = espeak_TextToPhonemes(&p, espeakCHARS_UTF8, 0x02 | 1 << 7 | (0x361 << 8));
        // NULL without advancing p would spin here, holding the lock forever.
        if (!r) break;
        size_t n = strlen(r);
        if (len + n + 2 > cap) {
            char *grown = realloc(out, (len + n + 2) * 2);
            if (!grown) break;
            out = grown;
            cap = (len + n + 2) * 2;
        }
        if (len) out[len++] = ' ';
        memcpy(out + len, r, n);
        len += n;
        out[len] = '\0';
    }
    pthread_mutex_unlock(&lock);
    (*env)->ReleaseStringUTFChars(env, text, in);
    jstring result = (*env)->NewStringUTF(env, out);
    free(out);
    return result;
}

// Pin a thread to the given CPUs. Kokoro's synthesis thread runs here
// so that it, like ONNX Runtime's worker, stays on the phone's fastest cores:
// on a big.LITTLE phone a thread on a LITTLE core is 5x slower.

// tid 0 means the calling thread. Any thread of this process can be pinned by
// its tid, which is how ONNX Runtime's worker (created inside the runtime) is.
JNIEXPORT jint JNICALL
Java_com_audioreadnative_kokoro_CpuAffinity_pinThread(JNIEnv *env, jclass cls, jint tid, jintArray cpus) {
    cpu_set_t set;
    CPU_ZERO(&set);
    jsize n = (*env)->GetArrayLength(env, cpus);
    jint *ids = (*env)->GetIntArrayElements(env, cpus, NULL);
    for (jsize i = 0; i < n; i++) CPU_SET(ids[i], &set);
    (*env)->ReleaseIntArrayElements(env, cpus, ids, JNI_ABORT);
    return sched_setaffinity(tid, sizeof(set), &set) == 0 ? 0 : errno;
}

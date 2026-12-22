// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
#include <jni.h>
#include <cstdint>
#include <new>
#include <vector>

#include "ALACBitUtilities.h"
#include "ALACDecoder.h"

namespace {

constexpr jsize COOKIE_LEN = 24;
constexpr jsize MAX_PACKET_LEN = 64 * 1024;
// Der Prädiktor schreibt bis zu 31 Startwerte, ohne die Blocklänge zu prüfen.
constexpr uint32_t MIN_FRAME_LENGTH = 32;
constexpr uint32_t MAX_FRAME_LENGTH = 16384;

struct Alac {
    ALACDecoder decoder;
    std::vector<uint8_t> input;
    std::vector<int16_t> pcm;
};

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_io_github_happyviet2003_betterairplay_media_NativeAlac_nativeInit(JNIEnv *env, jobject, jbyteArray cookie) {
    if (cookie == nullptr || env->GetArrayLength(cookie) != COOKIE_LEN) return 0;
    uint8_t bytes[COOKIE_LEN];
    env->GetByteArrayRegion(cookie, 0, COOKIE_LEN, reinterpret_cast<jbyte *>(bytes));

    auto *alac = new (std::nothrow) Alac();
    if (alac == nullptr) return 0;
    const bool ready = alac->decoder.Init(bytes, COOKIE_LEN) == 0;
    const ALACSpecificConfig &config = alac->decoder.mConfig;
    if (!ready || config.bitDepth != 16 || config.numChannels < 1 || config.numChannels > 2 ||
        config.frameLength < MIN_FRAME_LENGTH || config.frameLength > MAX_FRAME_LENGTH) {
        delete alac;
        return 0;
    }
    alac->pcm.resize(config.frameLength * config.numChannels);
    return reinterpret_cast<jlong>(alac);
}

// Liefert die Zahl der Samples je Kanal oder -1.
JNIEXPORT jint JNICALL
Java_io_github_happyviet2003_betterairplay_media_NativeAlac_nativeDecode(
        JNIEnv *env, jobject, jlong handle, jbyteArray packet, jshortArray output) {
    auto *alac = reinterpret_cast<Alac *>(handle);
    if (alac == nullptr || packet == nullptr || output == nullptr) return -1;
    const uint32_t frameLength = alac->decoder.mConfig.frameLength;
    const uint32_t channels = alac->decoder.mConfig.numChannels;
    const jsize length = env->GetArrayLength(packet);
    if (length <= 0 || length > MAX_PACKET_LEN ||
        env->GetArrayLength(output) < static_cast<jsize>(alac->pcm.size())) {
        return -1;
    }

    // Apples Decoder prüft das Ende erst nach einem ganzen Element. Bei kaputten Paketen liest er bis dahin
    // höchstens so weit in die Nullen hinter dem Paket.
    alac->input.assign(2 * static_cast<size_t>(length) + 8 * frameLength + 1024, 0);
    env->GetByteArrayRegion(packet, 0, length, reinterpret_cast<jbyte *>(alac->input.data()));

    BitBuffer bits;
    BitBufferInit(&bits, alac->input.data(), static_cast<uint32_t>(length));
    uint32_t samples = 0;
    const int32_t status = alac->decoder.Decode(
            &bits, reinterpret_cast<uint8_t *>(alac->pcm.data()), frameLength, channels, &samples);
    if (status != 0 || samples > frameLength) return -1;

    env->SetShortArrayRegion(output, 0, static_cast<jsize>(samples * channels), alac->pcm.data());
    return static_cast<jint>(samples);
}

JNIEXPORT void JNICALL
Java_io_github_happyviet2003_betterairplay_media_NativeAlac_nativeRelease(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<Alac *>(handle);
}

}  // extern "C"

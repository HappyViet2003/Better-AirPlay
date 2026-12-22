// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
#include <jni.h>
#include "playfair/playfair.h"

#define KEY_MESSAGE_LEN 164
#define WRAPPED_KEY_LEN 72
#define KEY_LEN 16
// Byte 12 wählt eine von vier Tabellen, playfair benutzt es ungeprüft als Index.
#define MODE_INDEX 12
#define MODE_COUNT 4

// playfair liest feste Positionen. Die Eingaben kommen aus dem Netz, deshalb nur exakte Längen annehmen.
JNIEXPORT jbyteArray JNICALL
Java_io_github_happyviet2003_betterairplay_media_NativeFairPlay_nativeDecrypt(
        JNIEnv *env, jobject thiz, jbyteArray keyMessage, jbyteArray wrappedKey) {
    if (keyMessage == NULL || wrappedKey == NULL ||
        (*env)->GetArrayLength(env, keyMessage) != KEY_MESSAGE_LEN ||
        (*env)->GetArrayLength(env, wrappedKey) != WRAPPED_KEY_LEN) {
        return NULL;
    }
    unsigned char message[KEY_MESSAGE_LEN];
    unsigned char wrapped[WRAPPED_KEY_LEN];
    unsigned char key[KEY_LEN];
    (*env)->GetByteArrayRegion(env, keyMessage, 0, KEY_MESSAGE_LEN, (jbyte *) message);
    (*env)->GetByteArrayRegion(env, wrappedKey, 0, WRAPPED_KEY_LEN, (jbyte *) wrapped);
    if (message[MODE_INDEX] >= MODE_COUNT) return NULL;

    playfair_decrypt(message, wrapped, key);

    jbyteArray result = (*env)->NewByteArray(env, KEY_LEN);
    if (result != NULL) (*env)->SetByteArrayRegion(env, result, 0, KEY_LEN, (jbyte *) key);
    return result;
}

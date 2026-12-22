// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.
package io.github.happyviet2003.betterairplay.core.airplay

import com.dd.plist.BinaryPropertyListParser
import com.dd.plist.BinaryPropertyListWriter
import com.dd.plist.NSArray
import com.dd.plist.NSData
import com.dd.plist.NSDictionary
import com.dd.plist.NSNumber
import com.dd.plist.NSObject
import com.dd.plist.NSString

/** Binäre Plists als gewöhnliche Kotlin-Typen. */
internal object PlistCodec {
    private const val MAX_BYTES = 1024 * 1024
    private const val MAX_VALUES = 100_000

    fun encode(map: Map<String, Any>): ByteArray = BinaryPropertyListWriter.writeToArray(toNs(map))

    /** @throws IllegalArgumentException bei allem, was kein brauchbares Plist-Wörterbuch ist. */
    fun decode(bytes: ByteArray): Map<String, Any?> {
        require(bytes.size <= MAX_BYTES) { "Plist zu groß: ${bytes.size} Bytes" }
        val decoded = try {
            fromNs(BinaryPropertyListParser.parse(bytes), intArrayOf(MAX_VALUES))
        } catch (e: VirtualMachineError) {
            // Zu tief verschachtelt oder mit einer erfundenen Länge, für die der Parser sofort Speicher anfordert.
            // Unbehandelt würde das die ganze App beenden.
            throw IllegalArgumentException("Plist sprengt Stapel oder Speicher")
        } catch (e: Exception) {
            throw IllegalArgumentException("Plist nicht lesbar", e)
        }
        @Suppress("UNCHECKED_CAST")
        return decoded as? Map<String, Any?> ?: throw IllegalArgumentException("Plist ist kein Wörterbuch")
    }

    private fun toNs(value: Any?): NSObject = when (value) {
        is String -> NSString(value)
        is Boolean -> NSNumber(value)
        is Int -> NSNumber(value.toLong())
        is Long -> NSNumber(value)
        is Double -> NSNumber(value)
        is ByteArray -> NSData(value)
        is Map<*, *> -> NSDictionary().apply { value.forEach { (key, entry) -> put(key.toString(), toNs(entry)) } }
        is List<*> -> NSArray(*value.map { toNs(it) }.toTypedArray())
        else -> throw IllegalArgumentException("Typ nicht unterstützt: $value")
    }

    private fun fromNs(value: NSObject?, budget: IntArray): Any? {
        // Listen dürfen dasselbe Objekt mehrfach nennen, so würden aus 200 Bytes sonst Milliarden Einträge.
        require(--budget[0] >= 0) { "Plist mit zu vielen Einträgen" }
        return when (value) {
            null -> null
            is NSDictionary -> value.allKeys().associateWith { fromNs(value.objectForKey(it), budget) }
            is NSArray -> value.array.map { fromNs(it, budget) }
            is NSData -> value.bytes()
            is NSString -> value.content
            is NSNumber -> when {
                value.isBoolean -> value.boolValue()
                value.isInteger -> value.longValue()
                else -> value.doubleValue()
            }
            else -> value.toString()
        }
    }
}

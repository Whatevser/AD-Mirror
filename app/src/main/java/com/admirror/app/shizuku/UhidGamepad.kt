package com.admirror.app.shizuku

import android.annotation.SuppressLint
import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin Linux /dev/uhid virtual Xbox 360 HID gamepad (identical descriptor & 15-byte report
 * format to scrcpy --gamepad=uhid). Requires zero NDK/C++ because /dev/uhid uses plain write().
 */
class UhidGamepad(private val logger: (String) -> Unit) {

    companion object {
        private const val UHID_CREATE2 = 11
        private const val UHID_INPUT2 = 12
        private const val BUS_VIRTUAL: Short = 0x06
        private const val VENDOR_XBOX360 = 0x045e
        private const val PRODUCT_XBOX360 = 0x028e
        private const val DEVICE_NAME = "Microsoft X-Box 360 Pad"
        private const val INPUT_PORT = "admirror:gamepad0"

        // Exact scrcpy hid_gamepad.c HID report descriptor (15-byte input reports)
        private val REPORT_DESC = byteArrayOf(
            0x05, 0x01,       // Usage Page (Generic Desktop)
            0x09, 0x05,       // Usage (Gamepad)
            0xA1.toByte(), 0x01, // Collection (Application)
            0xA1.toByte(), 0x00, // Collection (Physical)

            // 4x 16-bit axes: Left X/Y, Right Rx/Ry (0..65535)
            0x05, 0x01,
            0x09, 0x30,
            0x09, 0x31,
            0x09, 0x33,
            0x09, 0x34,
            0x15, 0x00,
            0x27, 0xFF.toByte(), 0xFF.toByte(), 0x00, 0x00,
            0x75, 0x10,
            0x95.toByte(), 0x04,
            0x81.toByte(), 0x02,

            // 2x 16-bit triggers: Z (L2), Rz (R2) (0..32767)
            0x05, 0x01,
            0x09, 0x32,
            0x09, 0x35,
            0x15, 0x00,
            0x26, 0xFF.toByte(), 0x7F,
            0x75, 0x10,
            0x95.toByte(), 0x02,
            0x81.toByte(), 0x02,

            // 16x 1-bit buttons
            0x05, 0x09,
            0x19, 0x01,
            0x29, 0x10,
            0x15, 0x00,
            0x25, 0x01,
            0x95.toByte(), 0x10,
            0x75, 0x01,
            0x81.toByte(), 0x02,

            // 4-bit Hat switch (D-pad 1..8, 0=null)
            0x05, 0x01,
            0x09, 0x39,
            0x15, 0x01,
            0x25, 0x08,
            0x75, 0x04,
            0x95.toByte(), 0x01,
            0x81.toByte(), 0x42,

            0xC0.toByte(),
            0xC0.toByte()
        )
    }

    @Volatile
    private var fd: FileDescriptor? = null

    @Volatile
    private var associatedDisplayUniqueId: String? = null

    @Volatile
    var uhidFailedPermanently: Boolean = false
        private set

    fun isOpen(): Boolean = fd != null

    @Synchronized
    fun ensureOpen(displayUniqueId: String?): Boolean {
        if (fd != null) {
            if (displayUniqueId != associatedDisplayUniqueId) {
                updateDisplayAssociation(displayUniqueId)
            }
            return true
        }
        if (uhidFailedPermanently) return false

        return try {
            val opened = Os.open("/dev/uhid", OsConstants.O_RDWR, 0)
            val usePort = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && !displayUniqueId.isNullOrEmpty()
            val req = buildCreate2Request(if (usePort) INPUT_PORT else null)
            Os.write(opened, req, 0, req.size)
            fd = opened
            if (usePort) {
                updateDisplayAssociation(displayUniqueId)
            }
            logger("UHID Xbox 360 gamepad created (/dev/uhid, port=${if (usePort) INPUT_PORT else "default"})")
            true
        } catch (t: Throwable) {
            uhidFailedPermanently = true
            logger("UHID /dev/uhid unavailable (${t.javaClass.simpleName}: ${t.message}) — using InputEvent gamepad fallback")
            false
        }
    }

    @Synchronized
    fun sendReport(
        lx: Float, ly: Float,
        rx: Float, ry: Float,
        l2: Float, r2: Float,
        buttonsMask: Int,
        hat: Int
    ): Boolean {
        val currentFd = fd ?: return false
        return try {
            val report = ByteBuffer.allocate(15).order(ByteOrder.LITTLE_ENDIAN)
            report.putShort(floatStickToU16(lx).toShort())
            report.putShort(floatStickToU16(ly).toShort())
            report.putShort(floatStickToU16(rx).toShort())
            report.putShort(floatStickToU16(ry).toShort())
            report.putShort(floatTriggerToU15(l2).toShort())
            report.putShort(floatTriggerToU15(r2).toShort())
            report.putShort((buttonsMask and 0xFFFF).toShort())
            report.put((hat and 0x0F).toByte())

            val req = ByteBuffer.allocate(6 + 15).order(ByteOrder.nativeOrder())
            req.putInt(UHID_INPUT2)
            req.putShort(15)
            req.put(report.array())
            val bytes = req.array()
            Os.write(currentFd, bytes, 0, bytes.size)
            true
        } catch (t: Throwable) {
            logger("UHID write failed: ${t.message}")
            close()
            false
        }
    }

    @Synchronized
    fun close() {
        val currentFd = fd
        fd = null
        if (currentFd != null) {
            try { Os.close(currentFd) } catch (_: Throwable) {}
            logger("UHID gamepad closed")
        }
        removeDisplayAssociation()
    }

    private fun floatStickToU16(v: Float): Int {
        val clamped = v.coerceIn(-1f, 1f)
        return ((clamped + 1f) * 0.5f * 65535f).toInt().coerceIn(0, 65535)
    }

    private fun floatTriggerToU15(v: Float): Int {
        val clamped = v.coerceIn(0f, 1f)
        return (clamped * 32767f).toInt().coerceIn(0, 32767)
    }

    private fun buildCreate2Request(phys: String?): ByteArray {
        val buf = ByteBuffer.allocate(280 + REPORT_DESC.size).order(ByteOrder.nativeOrder())
        buf.putInt(UHID_CREATE2)

        val nameBytes = DEVICE_NAME.toByteArray(StandardCharsets.UTF_8)
        buf.put(nameBytes, 0, minOf(nameBytes.size, 127))

        if (!phys.isNullOrEmpty()) {
            buf.position(4 + 128)
            val physBytes = phys.toByteArray(StandardCharsets.US_ASCII)
            buf.put(physBytes, 0, minOf(physBytes.size, 63))
        }

        buf.position(4 + 256)
        buf.putShort(REPORT_DESC.size.toShort())
        buf.putShort(BUS_VIRTUAL)
        buf.putInt(VENDOR_XBOX360)
        buf.putInt(PRODUCT_XBOX360)
        buf.putInt(0) // version
        buf.putInt(0) // country
        buf.put(REPORT_DESC)
        return buf.array()
    }

    @SuppressLint("PrivateApi")
    private fun updateDisplayAssociation(displayUniqueId: String?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return
        removeDisplayAssociation()
        if (displayUniqueId.isNullOrEmpty()) return
        try {
            val imgClass = Class.forName("android.hardware.input.InputManagerGlobal")
            val img = imgClass.getDeclaredMethod("getInstance").invoke(null)
            imgClass.getMethod("addUniqueIdAssociationByPort", String::class.java, String::class.java)
                .invoke(img, INPUT_PORT, displayUniqueId)
            associatedDisplayUniqueId = displayUniqueId
            logger("Associated UHID port $INPUT_PORT -> display uniqueId=$displayUniqueId")
        } catch (t: Throwable) {
            logger("UHID display association skipped: ${t.cause?.message ?: t.message}")
        }
    }

    @SuppressLint("PrivateApi")
    private fun removeDisplayAssociation() {
        val prev = associatedDisplayUniqueId ?: return
        associatedDisplayUniqueId = null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return
        try {
            val imgClass = Class.forName("android.hardware.input.InputManagerGlobal")
            val img = imgClass.getDeclaredMethod("getInstance").invoke(null)
            imgClass.getMethod("removeUniqueIdAssociationByPort", String::class.java, String::class.java)
                .invoke(img, INPUT_PORT, prev)
        } catch (_: Throwable) {
        }
    }
}

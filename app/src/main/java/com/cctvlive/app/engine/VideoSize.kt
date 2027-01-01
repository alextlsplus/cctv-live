package com.cctvlive.app.engine

import java.io.ByteArrayOutputStream

/**
 * 从测速时下载的分片样本里读出画面高度（像素）：解析 MPEG-TS 中 H.264 / H.265 的序列参数集。
 * 读不出来返回 0（例如 fMP4 分片或样本里没有关键帧）。
 */
object VideoSize {
    const val TIER_4K = 4
    const val TIER_2K = 3
    const val TIER_1080 = 2
    const val TIER_720 = 1
    const val TIER_LOW = 0

    fun tier(height: Int): Int = when {
        height >= 2000 -> TIER_4K
        height >= 1300 -> TIER_2K
        height >= 1000 -> TIER_1080
        height >= 650 -> TIER_720
        else -> TIER_LOW
    }

    fun label(height: Int): String = when (tier(height)) {
        TIER_4K -> "4K"
        TIER_2K -> "2K"
        TIER_1080 -> "1080p"
        TIER_720 -> "720p"
        else -> if (height > 0) "${height}p" else ""
    }

    fun detectHeight(data: ByteArray, length: Int): Int {
        return try {
            for (stream in elementaryStreams(data, length)) {
                val h = scan(stream, stream.size)
                if (h > 0) return h
            }
            0
        } catch (e: Throwable) {
            0
        }
    }

    /** TS：按 PID 拼回各路负载（参数集可能跨包）；非 TS 则原样扫描。 */
    private fun elementaryStreams(data: ByteArray, length: Int): List<ByteArray> {
        var offset = -1
        for (i in 0 until minOf(length - 376, 1024)) {
            if (data[i].toInt() == 0x47 && data[i + 188].toInt() == 0x47 && data[i + 376].toInt() == 0x47) {
                offset = i
                break
            }
        }
        if (offset < 0) return listOf(if (length == data.size) data else data.copyOf(length))
        val streams = LinkedHashMap<Int, ByteArrayOutputStream>()
        var p = offset
        while (p + 188 <= length) {
            if (data[p].toInt() != 0x47) {
                p++
                continue
            }
            val pid = ((data[p + 1].toInt() and 0x1F) shl 8) or (data[p + 2].toInt() and 0xFF)
            val afc = (data[p + 3].toInt() shr 4) and 0x3
            var start = p + 4
            if (afc and 0x2 != 0) start += 1 + (data[p + 4].toInt() and 0xFF)
            if (afc and 0x1 != 0 && pid >= 0x20 && pid != 0x1FFF && start < p + 188) {
                val out = streams[pid] ?: if (streams.size < 8) ByteArrayOutputStream().also { streams[pid] = it } else null
                out?.write(data, start, p + 188 - start)
            }
            p += 188
        }
        return streams.values.map { it.toByteArray() }
    }

    private fun scan(d: ByteArray, length: Int): Int {
        var i = 0
        while (i + 6 < length) {
            if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
                val b = d[i + 3].toInt() and 0xFF
                val h = when {
                    b == 0x42 && d[i + 4].toInt() == 0x01 -> hevcHeight(rbsp(d, i + 5, length))
                    b and 0x80 == 0 && b and 0x1F == 7 && b and 0x60 != 0 -> avcHeight(rbsp(d, i + 4, length))
                    else -> 0
                }
                if (h in 144..4800) return h
                i += 3
            } else {
                i++
            }
        }
        return 0
    }

    /** 取最多 256 字节并去掉防竞争字节（00 00 03 → 00 00）。 */
    private fun rbsp(d: ByteArray, from: Int, length: Int): ByteArray {
        val out = ByteArrayOutputStream(256)
        var zeros = 0
        var i = from
        while (i < length && out.size() < 256) {
            val v = d[i].toInt() and 0xFF
            if (zeros >= 2 && v == 3) {
                zeros = 0
            } else {
                if (zeros >= 2 && v == 1) break
                out.write(v)
                zeros = if (v == 0) zeros + 1 else 0
            }
            i++
        }
        return out.toByteArray()
    }

    private class Bits(private val d: ByteArray) {
        private var pos = 0
        fun u(n: Int): Int {
            var v = 0
            repeat(n) {
                val byte = pos shr 3
                if (byte >= d.size) throw IndexOutOfBoundsException()
                v = (v shl 1) or ((d[byte].toInt() shr (7 - (pos and 7))) and 1)
                pos++
            }
            return v
        }
        fun skip(n: Int) {
            pos += n
        }
        fun ue(): Int {
            var zeros = 0
            while (u(1) == 0) {
                if (++zeros > 31) throw IllegalStateException()
            }
            return if (zeros == 0) 0 else (1 shl zeros) - 1 + u(zeros)
        }
        fun se(): Int {
            val k = ue()
            return if (k and 1 == 1) (k + 1) / 2 else -(k / 2)
        }
    }

    private fun avcHeight(sps: ByteArray): Int {
        val b = Bits(sps)
        val profile = b.u(8)
        b.skip(16)
        b.ue()
        if (profile in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            val chroma = b.ue()
            if (chroma == 3) b.u(1)
            b.ue()
            b.ue()
            b.u(1)
            if (b.u(1) == 1) {
                for (i in 0 until if (chroma != 3) 8 else 12) {
                    if (b.u(1) == 1) {
                        var last = 8
                        var next = 8
                        repeat(if (i < 6) 16 else 64) {
                            if (next != 0) next = (last + b.se() + 256) % 256
                            if (next != 0) last = next
                        }
                    }
                }
            }
        }
        b.ue()
        when (b.ue()) {
            0 -> b.ue()
            1 -> {
                b.u(1)
                b.se()
                b.se()
                repeat(b.ue().coerceAtMost(255)) { b.se() }
            }
        }
        b.ue()
        b.u(1)
        val widthMbs = b.ue() + 1
        val heightUnits = b.ue() + 1
        val frameOnly = b.u(1)
        if (widthMbs * 16 !in 176..8192) return 0
        // 1080 编码为 1088，这里只用于分档，不再减去裁剪量
        val height = (2 - frameOnly) * heightUnits * 16
        return if (height == 1088) 1080 else height
    }

    private fun hevcHeight(sps: ByteArray): Int {
        val b = Bits(sps)
        b.u(4)
        val maxSub = b.u(3)
        b.u(1)
        b.skip(88)
        val profilePresent = BooleanArray(maxSub)
        val levelPresent = BooleanArray(maxSub)
        for (i in 0 until maxSub) {
            profilePresent[i] = b.u(1) == 1
            levelPresent[i] = b.u(1) == 1
        }
        if (maxSub > 0) b.skip(2 * (8 - maxSub))
        for (i in 0 until maxSub) {
            if (profilePresent[i]) b.skip(88)
            if (levelPresent[i]) b.skip(8)
        }
        b.ue()
        if (b.ue() == 3) b.u(1)
        val width = b.ue()
        val height = b.ue()
        if (width !in 176..8192) return 0
        return if (height == 1088) 1080 else height
    }
}

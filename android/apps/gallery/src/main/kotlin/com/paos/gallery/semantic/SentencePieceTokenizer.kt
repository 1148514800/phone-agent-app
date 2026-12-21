package com.paos.gallery.semantic

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Pure-Kotlin, zero-dependency SentencePiece `ModelProto` parser & BPE/Unigram tokenizer
 * compatible with Google SigLIP 2's multilingual Gemma `tokenizer.model` (256k vocab).
 *
 * Parses standard SentencePiece protobuf wire format directly:
 * - `ModelProto.pieces` (field 1, repeated length-delimited `SentencePiece`)
 *   - `SentencePiece.piece` (field 1, string)
 *   - `SentencePiece.score` (field 2, fixed32 float)
 *   - `SentencePiece.type` (field 3, varint enum: 1=NORMAL, 2=UNKNOWN, 3=CONTROL, 4=USER_DEFINED, 6=BYTE)
 * - `ModelProto.trainer_spec` (field 2, length-delimited)
 *   - `model_type` (field 3: 1=UNIGRAM, 2=BPE), `unk_id` (40), `bos_id` (41), `eos_id` (42), `pad_id` (43)
 */
class SentencePieceTokenizer private constructor(
    private val pieceToId: HashMap<String, Int>,
    private val idToScore: FloatArray,
    private val byteTokenIds: IntArray,
    val unkId: Int,
    val eosId: Int,
    val padId: Int,
    val isBpe: Boolean
) {
    val vocabSize: Int get() = idToScore.size

    /**
     * Encodes [text] into a fixed-length `[maxLength]` token ID array for SigLIP 2 text encoder:
     * lowercases (SigLIP 2 standard), normalizes whitespace to `▁`, applies BPE/Unigram merge
     * with UTF-8 byte fallback, appends `<eos>` (`eosId`), and pads with `padId`.
     */
    fun encode(text: String, maxLength: Int = DEFAULT_MAX_LENGTH): LongArray {
        val cleaned = text.trim().lowercase(Locale.ROOT).replace(WHITESPACE_REGEX, " ")
        val ids = ArrayList<Int>(maxLength)
        if (cleaned.isNotEmpty()) {
            // SentencePiece Gemma/SigLIP2 prepends ▁ to the normalized string and replaces spaces with ▁
            val normalized = SPIECE_UNDERLINE + cleaned.replace(' ', SPIECE_UNDERLINE)
            val tokens = if (isBpe) encodeBpe(normalized) else encodeUnigram(normalized)
            val maxContent = (maxLength - 1).coerceAtLeast(0)
            for (t in tokens) {
                if (ids.size >= maxContent) break
                ids.add(t)
            }
        }
        if (ids.size < maxLength) {
            ids.add(eosId)
        } else if (maxLength > 0) {
            ids[maxLength - 1] = eosId
        }
        return LongArray(maxLength) { idx ->
            if (idx < ids.size) ids[idx].toLong() else padId.toLong()
        }
    }

    private fun encodeBpe(normalized: String): List<Int> {
        // Initialize symbols as individual Unicode codepoints
        val symbols = ArrayList<String>(normalized.length)
        var i = 0
        while (i < normalized.length) {
            val cp = normalized.codePointAt(i)
            val len = Character.charCount(cp)
            symbols.add(normalized.substring(i, i + len))
            i += len
        }
        if (symbols.isEmpty()) return emptyList()

        // Iterative greedy BPE merge picking highest-score (least negative) valid merged symbol
        while (symbols.size > 1) {
            var bestIdx = -1
            var bestScore = Float.NEGATIVE_INFINITY
            var bestMerged: String? = null
            for (idx in 0 until symbols.size - 1) {
                val merged = symbols[idx] + symbols[idx + 1]
                val id = pieceToId[merged] ?: continue
                val score = idToScore[id]
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = idx
                    bestMerged = merged
                }
            }
            if (bestIdx < 0 || bestMerged == null) break
            symbols[bestIdx] = bestMerged
            symbols.removeAt(bestIdx + 1)
        }

        val out = ArrayList<Int>(symbols.size)
        for (sym in symbols) {
            val direct = pieceToId[sym]
            if (direct != null) {
                out.add(direct)
            } else {
                // UTF-8 byte fallback (`<0xXX>`)
                val bytes = sym.toByteArray(StandardCharsets.UTF_8)
                for (b in bytes) {
                    val bId = byteTokenIds[b.toInt() and 0xFF]
                    out.add(if (bId >= 0) bId else unkId)
                }
            }
        }
        return out
    }

    private fun encodeUnigram(normalized: String): List<Int> {
        val n = normalized.length
        val bestScore = FloatArray(n + 1) { Float.NEGATIVE_INFINITY }
        val prevPos = IntArray(n + 1) { -1 }
        val prevId = IntArray(n + 1) { unkId }
        bestScore[0] = 0f

        for (i in 0 until n) {
            if (bestScore[i] == Float.NEGATIVE_INFINITY) continue
            var matchedAny = false
            val maxLen = minOf(MAX_PIECE_CHARS, n - i)
            for (len in 1..maxLen) {
                val sub = normalized.substring(i, i + len)
                val id = pieceToId[sub] ?: continue
                val cand = bestScore[i] + idToScore[id]
                if (cand > bestScore[i + len]) {
                    bestScore[i + len] = cand
                    prevPos[i + len] = i
                    prevId[i + len] = id
                }
                matchedAny = true
            }
            if (!matchedAny) {
                val cpLen = Character.charCount(normalized.codePointAt(i))
                val cand = bestScore[i] - 100f
                if (cand > bestScore[i + cpLen]) {
                    bestScore[i + cpLen] = cand
                    prevPos[i + cpLen] = i
                    prevId[i + cpLen] = -1 // trigger byte fallback
                }
            }
        }

        val revPieces = ArrayList<Pair<Int, String>>()
        var cur = n
        while (cur > 0) {
            val p = prevPos[cur]
            if (p < 0) break
            revPieces.add(prevId[cur] to normalized.substring(p, cur))
            cur = p
        }
        revPieces.reverse()

        val out = ArrayList<Int>(revPieces.size)
        for ((id, text) in revPieces) {
            if (id >= 0) {
                out.add(id)
            } else {
                for (b in text.toByteArray(StandardCharsets.UTF_8)) {
                    val bId = byteTokenIds[b.toInt() and 0xFF]
                    out.add(if (bId >= 0) bId else unkId)
                }
            }
        }
        return out
    }

    companion object {
        const val DEFAULT_MAX_LENGTH = 64
        private const val SPIECE_UNDERLINE = '\u2581'
        private const val MAX_PIECE_CHARS = 32
        private val WHITESPACE_REGEX = Regex("\\s+")

        fun loadFromFile(file: File): SentencePieceTokenizer = loadFromBytes(file.readBytes())

        fun loadFromBytes(bytes: ByteArray): SentencePieceTokenizer {
            val pieces = ArrayList<String>(65536)
            val scores = ArrayList<Float>(65536)
            val byteTokenIds = IntArray(256) { -1 }

            var unkId = 3
            var eosId = 1
            var padId = 0
            var isBpe = true

            val reader = ProtoReader(bytes, 0, bytes.size)
            while (reader.hasRemaining()) {
                val tag = reader.readVarint32()
                val fieldNum = tag ushr 3
                val wireType = tag and 0x7
                when {
                    fieldNum == 1 && wireType == 2 -> {
                        val len = reader.readVarint32()
                        val end = reader.pos + len
                        var pieceStr = ""
                        var scoreVal = 0f
                        var typeVal = 1
                        val sub = ProtoReader(bytes, reader.pos, end)
                        while (sub.hasRemaining()) {
                            val subTag = sub.readVarint32()
                            val subField = subTag ushr 3
                            val subWire = subTag and 0x7
                            when {
                                subField == 1 && subWire == 2 -> pieceStr = sub.readString()
                                subField == 2 && subWire == 5 -> scoreVal = sub.readFixed32Float()
                                subField == 3 && subWire == 0 -> typeVal = sub.readVarint32()
                                else -> sub.skipField(subWire)
                            }
                        }
                        reader.pos = end
                        val idx = pieces.size
                        pieces.add(pieceStr)
                        scores.add(scoreVal)
                        if (typeVal == 6 && pieceStr.length == 6 && pieceStr.startsWith("<0x") && pieceStr.endsWith(">")) {
                            pieceStr.substring(3, 5).toIntOrNull(16)?.let { byteVal ->
                                if (byteVal in 0..255) byteTokenIds[byteVal] = idx
                            }
                        }
                    }
                    fieldNum == 2 && wireType == 2 -> {
                        val len = reader.readVarint32()
                        val end = reader.pos + len
                        val sub = ProtoReader(bytes, reader.pos, end)
                        while (sub.hasRemaining()) {
                            val subTag = sub.readVarint32()
                            val subField = subTag ushr 3
                            val subWire = subTag and 0x7
                            when {
                                subField == 3 && subWire == 0 -> {
                                    val mt = sub.readVarint32()
                                    isBpe = (mt == 2)
                                }
                                subField == 40 && subWire == 0 -> unkId = sub.readVarint32()
                                subField == 42 && subWire == 0 -> eosId = sub.readVarint32()
                                subField == 43 && subWire == 0 -> padId = sub.readVarint32()
                                else -> sub.skipField(subWire)
                            }
                        }
                        reader.pos = end
                    }
                    else -> reader.skipField(wireType)
                }
            }

            require(pieces.isNotEmpty()) { "Invalid SentencePiece tokenizer.model: zero vocabulary entries." }
            val pieceToId = HashMap<String, Int>(pieces.size * 2)
            val idToScore = FloatArray(pieces.size)
            for (i in pieces.indices) {
                pieceToId.putIfAbsent(pieces[i], i)
                idToScore[i] = scores[i]
            }
            // Respect explicit special tokens if present
            pieceToId["<pad>"]?.let { padId = it }
            pieceToId["<eos>"]?.let { eosId = it }
            pieceToId["<unk>"]?.let { unkId = it }

            return SentencePieceTokenizer(
                pieceToId = pieceToId,
                idToScore = idToScore,
                byteTokenIds = byteTokenIds,
                unkId = unkId,
                eosId = eosId,
                padId = padId,
                isBpe = isBpe
            )
        }

        private class ProtoReader(
            private val buf: ByteArray,
            var pos: Int,
            private val limit: Int
        ) {
            fun hasRemaining(): Boolean = pos < limit

            fun readVarint32(): Int {
                var result = 0
                var shift = 0
                while (pos < limit && shift < 35) {
                    val b = buf[pos++].toInt() and 0xFF
                    result = result or ((b and 0x7F) shl shift)
                    if ((b and 0x80) == 0) return result
                    shift += 7
                }
                return result
            }

            fun readVarint64(): Long {
                var result = 0L
                var shift = 0
                while (pos < limit && shift < 70) {
                    val b = buf[pos++].toInt() and 0xFF
                    result = result or ((b.toLong() and 0x7FL) shl shift)
                    if ((b and 0x80) == 0) return result
                    shift += 7
                }
                return result
            }

            fun readFixed32Float(): Float {
                if (pos + 4 > limit) {
                    pos = limit
                    return 0f
                }
                val bits = ByteBuffer.wrap(buf, pos, 4).order(ByteOrder.LITTLE_ENDIAN).int
                pos += 4
                return Float.fromBits(bits)
            }

            fun readString(): String {
                val len = readVarint32().coerceAtLeast(0)
                val end = (pos + len).coerceAtMost(limit)
                val s = String(buf, pos, end - pos, StandardCharsets.UTF_8)
                pos = end
                return s
            }

            fun skipField(wireType: Int) {
                when (wireType) {
                    0 -> readVarint64()
                    1 -> pos = (pos + 8).coerceAtMost(limit)
                    2 -> {
                        val len = readVarint32().coerceAtLeast(0)
                        pos = (pos + len).coerceAtMost(limit)
                    }
                    5 -> pos = (pos + 4).coerceAtMost(limit)
                    else -> pos = limit
                }
            }
        }
    }
}

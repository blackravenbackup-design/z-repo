package eu.kanade.tachiyomi.animeextension.en.reanime

/**
 * Minimal pure-JVM WebAssembly interpreter covering the small opcode subset
 * emitted by flixcloud.cc's per-request `w_payload` module (`_s`, `_r`, `_c`).
 * Works on Android API 21+ and standard JVMs with zero external dependencies.
 */
internal object MiniWasm {

    private const val MAX_STEPS = 1_000_000

    data class MixResult(
        val mixed: ByteArray,
        val playlistKey: ByteArray,
    )

    fun run(
        wasmBytes: ByteArray,
        frag1: ByteArray,
        frag2: ByteArray,
        frag3: ByteArray,
        seed: Int,
    ): MixResult {
        val module = parse(wasmBytes)
        val mem = ByteArray(maxOf(module.minMemPages, 1) * 65536)
        for (seg in module.dataSegments) {
            if (seg.offset >= 0 && seg.offset + seg.bytes.size <= mem.size) {
                System.arraycopy(seg.bytes, 0, mem, seg.offset, seg.bytes.size)
            }
        }
        val globals = module.globals.copyOf()

        val sIdx = module.exports["_s"] ?: error("Missing WASM export _s")
        val rIdx = module.exports["_r"] ?: error("Missing WASM export _r")
        val cIdx = module.exports["_c"] ?: error("Missing WASM export _c")

        val len = frag1.size
        val offA = 1000
        val offB = offA + len
        val offC = offB + len
        val offOut = offC + len
        require(offOut + len <= mem.size) { "WASM memory too small" }

        System.arraycopy(frag1, 0, mem, offA, len)
        System.arraycopy(frag2, 0, mem, offB, len)
        System.arraycopy(frag3, 0, mem, offC, len)

        exec(module, sIdx, intArrayOf(seed), mem, globals)
        exec(module, rIdx, intArrayOf(offA, offB, offC, offOut, len), mem, globals)
        val pkPtr = exec(module, cIdx, IntArray(0), mem, globals) ?: error("WASM _c returned no pointer")

        val mixed = mem.copyOfRange(offOut, offOut + len)
        require(pkPtr >= 0 && pkPtr + 32 <= mem.size) { "Invalid playlist key pointer: $pkPtr" }
        val pk = mem.copyOfRange(pkPtr, pkPtr + 32)
        return MixResult(mixed, pk)
    }

    private class DataSegment(val offset: Int, val bytes: ByteArray)

    private class FuncType(val paramCount: Int, val hasResult: Boolean)

    private class FuncBody(
        val paramCount: Int,
        val localCount: Int,
        val hasResult: Boolean,
        val code: ByteArray,
        val jumps: IntArray,
        val isLoop: BooleanArray,
    )

    private class Module(
        val minMemPages: Int,
        val globals: IntArray,
        val exports: Map<String, Int>,
        val functions: List<FuncBody>,
        val dataSegments: List<DataSegment>,
    )

    private class Reader(val bytes: ByteArray, var pos: Int = 0) {
        fun u8(): Int = bytes[pos++].toInt() and 0xFF

        fun uleb(): Int {
            var res = 0
            var shift = 0
            while (true) {
                val b = u8()
                res = res or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) return res
                shift += 7
            }
        }

        fun sleb(): Int {
            var res = 0
            var shift = 0
            var b: Int
            while (true) {
                b = u8()
                res = res or ((b and 0x7F) shl shift)
                shift += 7
                if ((b and 0x80) == 0) break
            }
            if (shift < 32 && (b and 0x40) != 0) {
                res = res or (-1 shl shift)
            }
            return res
        }

        fun bytes(n: Int): ByteArray {
            val out = bytes.copyOfRange(pos, pos + n)
            pos += n
            return out
        }

        fun str(): String {
            val n = uleb()
            return String(bytes(n), Charsets.UTF_8)
        }
    }

    private fun parse(raw: ByteArray): Module {
        require(raw.size >= 8 && raw[0] == 0x00.toByte() && raw[1] == 0x61.toByte() &&
            raw[2] == 0x73.toByte() && raw[3] == 0x6D.toByte()
        ) { "Invalid WASM header" }

        val r = Reader(raw, 8)
        val types = mutableListOf<FuncType>()
        val funcTypeIndices = mutableListOf<Int>()
        var minMemPages = 1
        val globals = mutableListOf<Int>()
        val exports = mutableMapOf<String, Int>()
        val functions = mutableListOf<FuncBody>()
        val dataSegments = mutableListOf<DataSegment>()

        while (r.pos < raw.size) {
            val secId = r.u8()
            val secSize = r.uleb()
            val secEnd = r.pos + secSize

            when (secId) {
                1 -> { // Type
                    val count = r.uleb()
                    repeat(count) {
                        r.u8() // 0x60 func
                        val pCount = r.uleb()
                        repeat(pCount) { r.u8() }
                        val rCount = r.uleb()
                        repeat(rCount) { r.u8() }
                        types.add(FuncType(pCount, rCount > 0))
                    }
                }
                3 -> { // Function
                    val count = r.uleb()
                    repeat(count) { funcTypeIndices.add(r.uleb()) }
                }
                5 -> { // Memory
                    val count = r.uleb()
                    repeat(count) {
                        val flags = r.u8()
                        minMemPages = r.uleb()
                        if ((flags and 0x01) != 0) r.uleb() // max
                    }
                }
                6 -> { // Global
                    val count = r.uleb()
                    repeat(count) {
                        r.u8() // valtype
                        r.u8() // mutability
                        globals.add(evalConstExpr(r))
                    }
                }
                7 -> { // Export
                    val count = r.uleb()
                    repeat(count) {
                        val name = r.str()
                        val kind = r.u8()
                        val idx = r.uleb()
                        if (kind == 0) exports[name] = idx
                    }
                }
                10 -> { // Code
                    val count = r.uleb()
                    for (i in 0 until count) {
                        val bodySize = r.uleb()
                        val bodyEnd = r.pos + bodySize
                        val declGroups = r.uleb()
                        var extraLocals = 0
                        repeat(declGroups) {
                            extraLocals += r.uleb()
                            r.u8() // valtype
                        }
                        val code = raw.copyOfRange(r.pos, bodyEnd)
                        r.pos = bodyEnd
                        val ft = types[funcTypeIndices[i]]
                        val (jumps, isLoop) = buildJumpTable(code)
                        functions.add(
                            FuncBody(
                                paramCount = ft.paramCount,
                                localCount = ft.paramCount + extraLocals,
                                hasResult = ft.hasResult,
                                code = code,
                                jumps = jumps,
                                isLoop = isLoop,
                            ),
                        )
                    }
                }
                11 -> { // Data
                    val count = r.uleb()
                    repeat(count) {
                        val mode = r.uleb()
                        require(mode == 0) { "Unsupported data segment mode: $mode" }
                        val offset = evalConstExpr(r)
                        val len = r.uleb()
                        dataSegments.add(DataSegment(offset, r.bytes(len)))
                    }
                }
            }

            r.pos = secEnd
        }

        return Module(minMemPages, globals.toIntArray(), exports, functions, dataSegments)
    }

    private fun evalConstExpr(r: Reader): Int {
        var value = 0
        while (true) {
            when (val op = r.u8()) {
                0x41 -> value = r.sleb()
                0x0B -> return value
                else -> error("Unsupported const expr op: 0x${op.toString(16)}")
            }
        }
    }

    private fun buildJumpTable(code: ByteArray): Pair<IntArray, BooleanArray> {
        val jumps = IntArray(code.size) { -1 }
        val isLoop = BooleanArray(code.size)
        val stack = ArrayDeque<Int>()
        val r = Reader(code, 0)

        while (r.pos < code.size) {
            val opPos = r.pos
            when (val op = r.u8()) {
                0x02 -> { // block
                    r.u8() // blocktype
                    stack.addLast(opPos)
                }
                0x03 -> { // loop
                    r.u8() // blocktype
                    isLoop[opPos] = true
                    stack.addLast(opPos)
                }
                0x0B -> { // end
                    if (stack.isNotEmpty()) {
                        val start = stack.removeLast()
                        jumps[start] = r.pos // position right after `end`
                        jumps[opPos] = start
                    }
                }
                0x0C, 0x0D, 0x20, 0x21, 0x22, 0x23, 0x24 -> r.uleb()
                0x41 -> r.sleb()
                0x28, 0x2C, 0x2D, 0x36, 0x3A -> {
                    r.uleb() // align
                    r.uleb() // offset
                }
                else -> {} // 0-operand instruction
            }
        }

        return jumps to isLoop
    }

    private fun exec(
        module: Module,
        funcIdx: Int,
        args: IntArray,
        mem: ByteArray,
        globals: IntArray,
    ): Int? {
        val fn = module.functions[funcIdx]
        val locals = IntArray(fn.localCount)
        System.arraycopy(args, 0, locals, 0, minOf(args.size, locals.size))

        val stack = IntArray(64)
        var sp = 0
        val control = IntArray(32)
        var cp = 0

        val r = Reader(fn.code, 0)
        var steps = 0

        fun branch(depth: Int) {
            val targetIdx = cp - 1 - depth
            val startPos = control[targetIdx]
            if (fn.isLoop[startPos]) {
                cp = targetIdx + 1
                // jump back right after loop opcode + blocktype byte
                r.pos = startPos + 2
            } else {
                cp = targetIdx
                r.pos = fn.jumps[startPos]
            }
        }

        while (r.pos < fn.code.size) {
            if (++steps > MAX_STEPS) error("WASM execution limit exceeded")
            val opPos = r.pos
            when (val op = r.u8()) {
                0x02, 0x03 -> { // block / loop
                    r.u8() // blocktype
                    control[cp++] = opPos
                }
                0x0B -> { // end
                    if (cp == 0) break
                    cp--
                }
                0x0C -> branch(r.uleb()) // br
                0x0D -> { // br_if
                    val depth = r.uleb()
                    if (stack[--sp] != 0) branch(depth)
                }
                0x0F -> break // return
                0x20 -> stack[sp++] = locals[r.uleb()] // local.get
                0x21 -> locals[r.uleb()] = stack[--sp] // local.set
                0x22 -> locals[r.uleb()] = stack[sp - 1] // local.tee
                0x23 -> stack[sp++] = globals[r.uleb()] // global.get
                0x24 -> globals[r.uleb()] = stack[--sp] // global.set
                0x28 -> { // i32.load
                    r.uleb()
                    val addr = stack[--sp] + r.uleb()
                    stack[sp++] = (mem[addr].toInt() and 0xFF) or
                        ((mem[addr + 1].toInt() and 0xFF) shl 8) or
                        ((mem[addr + 2].toInt() and 0xFF) shl 16) or
                        ((mem[addr + 3].toInt() and 0xFF) shl 24)
                }
                0x2C -> { // i32.load8_s
                    r.uleb()
                    val addr = stack[--sp] + r.uleb()
                    stack[sp++] = mem[addr].toInt()
                }
                0x2D -> { // i32.load8_u
                    r.uleb()
                    val addr = stack[--sp] + r.uleb()
                    stack[sp++] = mem[addr].toInt() and 0xFF
                }
                0x36 -> { // i32.store
                    r.uleb()
                    val off = r.uleb()
                    val value = stack[--sp]
                    val addr = stack[--sp] + off
                    mem[addr] = value.toByte()
                    mem[addr + 1] = (value ushr 8).toByte()
                    mem[addr + 2] = (value ushr 16).toByte()
                    mem[addr + 3] = (value ushr 24).toByte()
                }
                0x3A -> { // i32.store8
                    r.uleb()
                    val off = r.uleb()
                    val value = stack[--sp]
                    val addr = stack[--sp] + off
                    mem[addr] = value.toByte()
                }
                0x41 -> stack[sp++] = r.sleb() // i32.const
                0x45 -> { val a = stack[--sp]; stack[sp++] = if (a == 0) 1 else 0 } // i32.eqz
                0x46 -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = if (a == b) 1 else 0 }
                0x47 -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = if (a != b) 1 else 0 }
                0x48 -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = if (a < b) 1 else 0 }
                0x49 -> { val b = stack[--sp].toLong() and 0xFFFFFFFFL; val a = stack[--sp].toLong() and 0xFFFFFFFFL; stack[sp++] = if (a < b) 1 else 0 }
                0x4A -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = if (a > b) 1 else 0 }
                0x4B -> { val b = stack[--sp].toLong() and 0xFFFFFFFFL; val a = stack[--sp].toLong() and 0xFFFFFFFFL; stack[sp++] = if (a > b) 1 else 0 }
                0x4C -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = if (a <= b) 1 else 0 }
                0x4D -> { val b = stack[--sp].toLong() and 0xFFFFFFFFL; val a = stack[--sp].toLong() and 0xFFFFFFFFL; stack[sp++] = if (a <= b) 1 else 0 }
                0x4E -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = if (a >= b) 1 else 0 }
                0x4F -> { val b = stack[--sp].toLong() and 0xFFFFFFFFL; val a = stack[--sp].toLong() and 0xFFFFFFFFL; stack[sp++] = if (a >= b) 1 else 0 }
                0x6A -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = a + b }
                0x6B -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = a - b }
                0x6C -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = a * b }
                0x71 -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = a and b }
                0x72 -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = a or b }
                0x73 -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = a xor b }
                0x74 -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = a shl (b and 31) }
                0x75 -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = a shr (b and 31) }
                0x76 -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = a ushr (b and 31) }
                0x77 -> {
                    val b = stack[--sp] and 31
                    val a = stack[--sp]
                    stack[sp++] = (a shl b) or (a ushr ((32 - b) and 31))
                }
                0x78 -> {
                    val b = stack[--sp] and 31
                    val a = stack[--sp]
                    stack[sp++] = (a ushr b) or (a shl ((32 - b) and 31))
                }
                else -> error("Unsupported WASM op: 0x${op.toString(16)} at $opPos")
            }
        }

        return if (fn.hasResult && sp > 0) stack[sp - 1] else null
    }
}

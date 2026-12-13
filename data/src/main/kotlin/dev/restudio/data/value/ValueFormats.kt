package dev.restudio.data.value

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.google.gson.JsonSyntaxException
import dev.restudio.data.DataBundle
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Base64

/**
 * A way to show the bytes of a value. A format with [editable] also turns the text back into bytes.
 *
 * The formats of the language serializations show the value as JSON, without the classes of the language.
 */
enum class ValueFormat(val title: String, val editable: Boolean) {
  TEXT("Text", true),
  JSON("JSON", true),
  HEX("Hex", true),
  BASE64("Base64", true),
  MSGPACK("MessagePack", false),
  JAVA("Java serialization", false),
  PHP("PHP serialize", false),
  PICKLE("Python pickle", false);

  override fun toString(): String = title
}

/** Shows a value in a [ValueFormat] and reads an edited text back. */
object ValueFormats {
  private val gson = GsonBuilder().setPrettyPrinting().serializeNulls().disableHtmlEscaping().create()

  /** The format that fits [bytes] best: a serialization by its first bytes, JSON, text, or hex for other binary data. */
  fun detect(bytes: ByteArray): ValueFormat {
    if (bytes.size >= 2 && bytes[0] == 0xAC.toByte() && bytes[1] == 0xED.toByte()) return ValueFormat.JAVA
    if (bytes.size >= 2 && bytes[0] == 0x80.toByte() && bytes[1] in 2..5) return ValueFormat.PICKLE
    val text = utf8(bytes) ?: return if (looksLikeMessagePack(bytes)) ValueFormat.MSGPACK else ValueFormat.HEX
    if (isJson(text)) return ValueFormat.JSON
    if (PHP_START.containsMatchIn(text) && runCatching { PhpUnserializer(bytes).read() }.isSuccess) return ValueFormat.PHP
    return ValueFormat.TEXT
  }

  /** The text of [bytes] in [format]. It throws [IllegalArgumentException] when the bytes do not fit the format. */
  fun show(bytes: ByteArray, format: ValueFormat): String = when (format) {
    ValueFormat.TEXT -> String(bytes, Charsets.UTF_8)
    ValueFormat.JSON -> {
      val text = utf8(bytes) ?: throw IllegalArgumentException(DataBundle.message("value.error.utf8"))
      gson.toJson(parseJson(text))
    }
    ValueFormat.HEX -> hexDump(bytes)
    ValueFormat.BASE64 -> {
      val decoded = try {
        Base64.getDecoder().decode(String(bytes, Charsets.US_ASCII).trim())
      }
      catch (e: IllegalArgumentException) {
        throw IllegalArgumentException(DataBundle.message("value.error.format", format.title, e.message.orEmpty()))
      }
      utf8(decoded) ?: hex(decoded)
    }
    ValueFormat.MSGPACK -> tree(format) { MessagePackReader(bytes).readOne() }
    ValueFormat.JAVA -> tree(format) { JavaSerializationReader(bytes).read() }
    ValueFormat.PHP -> tree(format) { PhpUnserializer(bytes).read() }
    ValueFormat.PICKLE -> tree(format) { PickleReader(bytes).read() }
  }

  /** The bytes of the edited [text] in [format]. JSON must be valid, and it keeps the text as the user wrote it. */
  fun parse(text: String, format: ValueFormat): ByteArray = when (format) {
    ValueFormat.TEXT -> text.toByteArray(Charsets.UTF_8)
    ValueFormat.JSON -> {
      parseJson(text)
      text.toByteArray(Charsets.UTF_8)
    }
    ValueFormat.HEX -> {
      // A dump line can have its offset in front and its ASCII text between bars at the end.
      val digits = text.lines().joinToString("") { line ->
        line.replace(DUMP_OFFSET, "").replace(DUMP_ASCII, "")
      }.filterNot { it.isWhitespace() }
      require(digits.length % 2 == 0 && digits.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
        DataBundle.message("value.error.hex")
      }
      ByteArray(digits.length / 2) { digits.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
    ValueFormat.BASE64 -> Base64.getEncoder().encode(text.toByteArray(Charsets.UTF_8))
    else -> throw IllegalArgumentException(DataBundle.message("value.error.readonly", format.title))
  }

  /** The bytes as UTF-8 text, or null when they are not valid UTF-8. */
  fun utf8(bytes: ByteArray): String? = try {
    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
      .decode(ByteBuffer.wrap(bytes)).toString()
  }
  catch (_: CharacterCodingException) {
    null
  }

  fun hex(bytes: ByteArray): String =
    bytes.toList().chunked(16).joinToString("\n") { line -> line.joinToString(" ") { "%02x".format(it) } }

  /** A hex dump: the offset, 16 bytes in two groups of 8, and the printable ASCII text between bars. */
  fun hexDump(bytes: ByteArray): String = bytes.toList().chunked(16).withIndex().joinToString("\n") { (i, line) ->
    val hexPart = line.chunked(8).joinToString("  ") { group -> group.joinToString(" ") { "%02x".format(it) } }
    val ascii = line.joinToString("") { b -> (b.toInt() and 0xFF).let { if (it in 0x20..0x7E) it.toChar().toString() else "." } }
    "%08x  %-49s |%s|".format(i * 16, hexPart, ascii)
  }

  /** True for bytes that start like a MessagePack map or array and read as exactly one value. */
  private fun looksLikeMessagePack(bytes: ByteArray): Boolean {
    val first = bytes.firstOrNull()?.toInt()?.and(0xFF) ?: return false
    if (first !in 0x80..0x9F && first !in 0xDC..0xDF) return false
    return runCatching { MessagePackReader(bytes).readOne() }.isSuccess
  }

  private val DUMP_OFFSET = Regex("""^\s*[0-9a-fA-F]{8}\s{2}""")
  private val DUMP_ASCII = Regex("""\s*\|.*\|\s*$""")

  private fun isJson(text: String): Boolean {
    val trimmed = text.trim()
    if (!(trimmed.startsWith("{") && trimmed.endsWith("}")) && !(trimmed.startsWith("[") && trimmed.endsWith("]"))) return false
    return runCatching { parseJson(trimmed) }.isSuccess
  }

  private fun parseJson(text: String): JsonElement = try {
    JsonParser.parseString(text)
  }
  catch (e: JsonSyntaxException) {
    throw IllegalArgumentException(DataBundle.message("value.error.format", "JSON", e.cause?.message ?: e.message.orEmpty()))
  }

  private fun tree(format: ValueFormat, read: () -> Any?): String {
    val value = try {
      read()
    }
    catch (e: IllegalArgumentException) {
      throw IllegalArgumentException(DataBundle.message("value.error.format", format.title, e.message.orEmpty()))
    }
    catch (e: IndexOutOfBoundsException) {
      throw IllegalArgumentException(DataBundle.message("value.error.format", format.title, DataBundle.message("value.error.end")))
    }
    return gson.toJson(gson.toJsonTree(value))
  }

  private val PHP_START = Regex("""^(?:[aO]:\d+:|s:\d+:"|[ibd]:[-\d.E+]+;|N;)""")
}

/** Reads bytes from the start to the end, and fails at the end of the data. */
internal open class ByteReader(protected val data: ByteArray) {
  protected var pos = 0

  fun u8(): Int {
    if (pos >= data.size) throw IndexOutOfBoundsException()
    return data[pos++].toInt() and 0xFF
  }

  fun bytes(n: Int): ByteArray {
    require(n >= 0 && pos + n <= data.size) { "length $n at $pos" }
    return data.copyOfRange(pos, pos + n).also { pos += n }
  }

  fun be(n: Int): Long {
    var v = 0L
    repeat(n) { v = (v shl 8) or u8().toLong() }
    return v
  }

  fun le(n: Int): Long {
    var v = 0L
    for (i in 0 until n) v = v or (u8().toLong() shl (8 * i))
    return v
  }

  val atEnd: Boolean get() = pos >= data.size

  fun text(b: ByteArray) = String(b, Charsets.UTF_8)
}

/** MessagePack: all the types of the specification. A bin value shows as base64; an ext value shows its type and hex. */
internal class MessagePackReader(data: ByteArray) : ByteReader(data) {
  /** Reads one value, and fails when bytes come after it: random binary data must not read as a list of numbers. */
  fun readOne(): Any? = read().also { require(atEnd) { "data after the value at $pos" } }

  fun read(): Any? {
    val b = u8()
    return when {
      b <= 0x7F -> b
      b in 0x80..0x8F -> map(b and 0x0F)
      b in 0x90..0x9F -> array(b and 0x0F)
      b in 0xA0..0xBF -> text(bytes(b and 0x1F))
      b >= 0xE0 -> b - 256
      else -> when (b) {
        0xC0 -> null
        0xC2 -> false
        0xC3 -> true
        0xC4 -> bin(be(1))
        0xC5 -> bin(be(2))
        0xC6 -> bin(be(4))
        0xC7 -> ext(be(1))
        0xC8 -> ext(be(2))
        0xC9 -> ext(be(4))
        0xCA -> java.lang.Float.intBitsToFloat(be(4).toInt())
        0xCB -> java.lang.Double.longBitsToDouble(be(8))
        0xCC -> be(1)
        0xCD -> be(2)
        0xCE -> be(4)
        0xCF -> java.lang.Long.toUnsignedString(be(8))
        0xD0 -> be(1).toByte()
        0xD1 -> be(2).toShort()
        0xD2 -> be(4).toInt()
        0xD3 -> be(8)
        0xD4 -> ext(1)
        0xD5 -> ext(2)
        0xD6 -> ext(4)
        0xD7 -> ext(8)
        0xD8 -> ext(16)
        0xD9 -> text(bytes(be(1).toInt()))
        0xDA -> text(bytes(be(2).toInt()))
        0xDB -> text(bytes(be(4).toInt()))
        0xDC -> array(be(2).toInt())
        0xDD -> array(be(4).toInt())
        0xDE -> map(be(2).toInt())
        0xDF -> map(be(4).toInt())
        else -> throw IllegalArgumentException("unknown byte 0x%02x".format(b))
      }
    }
  }

  private fun array(n: Int) = List(n) { read() }

  private fun map(n: Int): Map<String, Any?> = LinkedHashMap<String, Any?>().apply { repeat(n) { put(read().toString(), read()) } }

  private fun bin(n: Long) = mapOf("bin" to Base64.getEncoder().encodeToString(bytes(n.toInt())))

  private fun ext(n: Long): Map<String, Any?> {
    val type = u8().toByte()
    return mapOf("ext" to type, "hex" to ValueFormats.hex(bytes(n.toInt())))
  }
}

/** PHP `serialize()`: null, bool, int, float, string, array and object. An object shows its class as `__class`. */
internal class PhpUnserializer(data: ByteArray) : ByteReader(data) {
  fun read(): Any? = value().also { require(atEnd) { "data after the value at $pos" } }

  private fun value(): Any? {
    val type = u8().toChar()
    return when (type) {
      'N' -> null.also { expect(';') }
      'b' -> (until(';') == "1")
      'i' -> until(';').toLong()
      'd' -> until(';').let { it.toDoubleOrNull() ?: it }
      's' -> {
        expect(':')
        val n = until(':').toInt()
        expect('"')
        text(bytes(n)).also { expect('"'); expect(';') }
      }
      'a' -> {
        expect(':')
        entries(until(':').toInt())
      }
      'O', 'C' -> {
        expect(':')
        val n = until(':').toInt()
        expect('"')
        val name = text(bytes(n))
        expect('"')
        expect(':')
        if (type == 'C') {
          val len = until(':').toInt()
          expect('{')
          mapOf("__class" to name, "__data" to text(bytes(len))).also { expect('}') }
        }
        else {
          // A private property is "\0Class\0name", a protected one is "\0*\0name".
          linkedMapOf<String, Any?>("__class" to name) + entries(until(':').toInt()).mapKeys { it.key.substringAfterLast('\u0000') }
        }
      }
      'E' -> {
        expect(':')
        val n = until(':').toInt()
        expect('"')
        mapOf("__enum" to text(bytes(n))).also { expect('"'); expect(';') }
      }
      'r', 'R' -> mapOf("__reference" to until(';').toInt())
      else -> throw IllegalArgumentException("unknown type '$type' at ${pos - 1}")
    }
  }

  private fun entries(n: Int): Map<String, Any?> {
    expect('{')
    val map = LinkedHashMap<String, Any?>()
    repeat(n) { map[value().toString()] = value() }
    expect('}')
    return map
  }

  private fun expect(c: Char) {
    val got = u8().toChar()
    require(got == c) { "'$c' expected at ${pos - 1}, found '$got'" }
  }

  /** Reads after a `:` up to [end], for example the number in `i:42;`. */
  private fun until(end: Char): String {
    if (data.getOrNull(pos)?.toInt()?.toChar() == ':') pos++
    val start = pos
    while (u8().toChar() != end) continue
    return String(data, start, pos - start - 1, Charsets.UTF_8)
  }
}

/**
 * Python `pickle`, protocols 0 to 5: the opcodes of the standard types. An object shows as its class with the
 * arguments and the state, because the reader cannot run Python code.
 */
internal class PickleReader(data: ByteArray) : ByteReader(data) {
  private val stack = ArrayList<Any?>()
  private val marks = ArrayList<Int>()
  private val memo = HashMap<Long, Any?>()

  private object Mark

  fun read(): Any? {
    while (true) {
      val op = u8()
      when (op) {
        0x80 -> u8() // PROTO
        0x95 -> le(8) // FRAME
        '.'.code -> return pop()
        '('.code -> marks += stack.size
        '}'.code -> push(LinkedHashMap<String, Any?>())
        ']'.code -> push(ArrayList<Any?>())
        ')'.code -> push(emptyList<Any?>())
        0x8F -> push(LinkedHashSet<Any?>())
        'N'.code -> push(null)
        0x88 -> push(true)
        0x89 -> push(false)
        'J'.code -> push(le(4).toInt())
        'K'.code -> push(u8())
        'M'.code -> push(le(2).toInt())
        0x8A -> push(longBytes(u8()))
        0x8B -> push(longBytes(le(4).toInt()))
        'I'.code -> line().let { push(when (it) { "01" -> true; "00" -> false; else -> it.toLong() }) }
        'L'.code -> push(line().removeSuffix("L"))
        'G'.code -> push(java.lang.Double.longBitsToDouble(be(8)))
        'F'.code -> push(line().toDouble())
        'X'.code -> push(text(bytes(le(4).toInt())))
        0x8C -> push(text(bytes(u8())))
        0x8D -> push(text(bytes(le(8).toInt())))
        'V'.code -> push(line())
        'T'.code -> push(text(bytes(le(4).toInt())))
        'U'.code -> push(text(bytes(u8())))
        'S'.code -> push(line().trim('\'', '"'))
        'B'.code -> push(binary(le(4).toInt()))
        'C'.code -> push(binary(u8()))
        0x8E, 0x96 -> push(binary(le(8).toInt()))
        't'.code -> push(popMark())
        0x85 -> push(listOf(pop()))
        0x86 -> { val b = pop(); push(listOf(pop(), b)) }
        0x87 -> { val c = pop(); val b = pop(); push(listOf(pop(), b, c)) }
        'l'.code -> push(ArrayList(popMark()))
        'd'.code -> push(LinkedHashMap<String, Any?>().apply { popMark().chunked(2).forEach { put(it[0].toString(), it.getOrNull(1)) } })
        'a'.code -> { val v = pop(); collection(top()).add(v) }
        'e'.code -> { val items = popMark(); collection(top()).addAll(items) }
        0x90 -> { val items = popMark(); collection(top()).addAll(items) }
        0x91 -> push(LinkedHashSet(popMark()))
        's'.code -> { val v = pop(); val k = pop(); dict(top())[k.toString()] = v }
        'u'.code -> { val items = popMark(); val map = dict(top()); items.chunked(2).forEach { map[it[0].toString()] = it.getOrNull(1) } }
        0x94 -> memo[memo.size.toLong()] = top()
        'q'.code -> memo[u8().toLong()] = top()
        'r'.code -> memo[le(4)] = top()
        'p'.code -> memo[line().toLong()] = top()
        'h'.code -> push(memo[u8().toLong()])
        'j'.code -> push(memo[le(4)])
        'g'.code -> push(memo[line().toLong()])
        'c'.code -> push(mapOf("__class" to line() + "." + line()))
        0x93 -> { val name = pop(); push(mapOf("__class" to "${pop()}.$name")) }
        'R'.code -> { val args = pop(); push(linkedMapOf("__class" to className(pop()), "args" to args)) }
        0x81 -> { val args = pop(); push(linkedMapOf("__class" to className(pop()), "args" to args)) }
        0x92 -> { val kwargs = pop(); val args = pop(); push(linkedMapOf("__class" to className(pop()), "args" to args, "kwargs" to kwargs)) }
        'b'.code -> { val state = pop(); val obj = top(); if (obj is MutableMap<*, *>) dict(obj)["state"] = state }
        '0'.code -> pop()
        '1'.code -> popMark()
        '2'.code -> push(top())
        else -> throw IllegalArgumentException("unknown opcode 0x%02x at %d".format(op, pos - 1))
      }
    }
  }

  private fun push(v: Any?) = stack.add(v)
  private fun pop(): Any? = stack.removeAt(stack.size - 1).takeUnless { it === Mark }
  private fun top(): Any? = stack.last()

  private fun popMark(): List<Any?> {
    val start = marks.removeAt(marks.size - 1)
    val items = ArrayList(stack.subList(start, stack.size))
    while (stack.size > start) stack.removeAt(stack.size - 1)
    return items
  }

  private fun className(v: Any?) = (v as? Map<*, *>)?.get("__class") ?: v.toString()

  @Suppress("UNCHECKED_CAST")
  private fun collection(v: Any?): MutableCollection<Any?> =
    v as? MutableCollection<Any?> ?: throw IllegalArgumentException("not a list at $pos")

  @Suppress("UNCHECKED_CAST")
  private fun dict(v: Any?): MutableMap<String, Any?> =
    v as? MutableMap<String, Any?> ?: throw IllegalArgumentException("not a dict at $pos")

  private fun line(): String {
    val start = pos
    while (u8() != '\n'.code) continue
    return String(data, start, pos - start - 1, Charsets.UTF_8)
  }

  private fun longBytes(n: Int): Any {
    if (n == 0) return 0
    val b = bytes(n).reversedArray()
    return java.math.BigInteger(b).let { if (it.bitLength() < 63) it.toLong() else it.toString() }
  }

  private fun binary(n: Int) = mapOf("bytes" to Base64.getEncoder().encodeToString(bytes(n)))
}

/**
 * Java `ObjectOutputStream` data, without the classes: an object shows its class, its fields and the data of its
 * `writeObject` method. The reader follows the grammar of the Java Object Serialization Specification, chapter 6.
 */
internal class JavaSerializationReader(data: ByteArray) : ByteReader(data) {
  private class ClassDesc(val name: String, val flags: Int, val fields: List<Pair<Char, String>>, val superDesc: ClassDesc?)

  /** The block data of a writeObject method. It shows as hex, unless a known class reads it. */
  private class Block(val bytes: ByteArray)

  private val handles = ArrayList<Any?>()

  fun read(): Any? {
    require(be(2) == 0xACEDL && be(2) == 5L) { "no Java serialization header" }
    val values = mutableListOf<Any?>()
    while (!atEnd) values += content()
    return clean(values.singleOrNull() ?: values)
  }

  private fun content(): Any? = when (val tc = u8()) {
    0x77 -> Block(bytes(u8()))
    0x7A -> Block(bytes(be(4).toInt()))
    else -> obj(tc)
  }

  private fun obj(tc: Int = u8()): Any? = when (tc) {
    0x70 -> null
    0x71 -> handles[(be(4) - 0x7E0000).toInt()].let { if (it is ClassDesc) mapOf("__class" to it.name) else it }
    0x74 -> newHandle(readUtf(be(2).toInt()))
    0x7C -> newHandle(readUtf(be(8).toInt()))
    0x76 -> mapOf("__class" to (classDesc(u8())?.name ?: "null")).also { newHandle(it) }
    0x72, 0x7D -> classDesc(tc)?.let { mapOf("__class" to it.name) }
    0x75 -> array()
    0x7E -> {
      val desc = classDesc(u8())
      val handle = handles.size
      handles += null
      val name = obj()
      mapOf("__enum" to "${desc?.name}.$name").also { handles[handle] = it }
    }
    0x73 -> instance()
    0x79 -> obj()
    0x7B -> mapOf("__exception" to obj())
    else -> throw IllegalArgumentException("unknown type code 0x%02x at %d".format(tc, pos - 1))
  }

  private fun newHandle(v: Any?): Any? = v.also { handles += it }

  private fun classDesc(tc: Int): ClassDesc? = when (tc) {
    0x70 -> null
    0x71 -> handles[(be(4) - 0x7E0000).toInt()] as ClassDesc
    0x72 -> {
      val name = readUtf(be(2).toInt())
      be(8) // serialVersionUID
      val handle = handles.size
      handles += null
      val flags = u8()
      val fields = List(be(2).toInt()) {
        val type = u8().toChar()
        val field = readUtf(be(2).toInt())
        if (type == 'L' || type == '[') obj() // the type name of the field
        type to field
      }
      skipAnnotation()
      ClassDesc(name, flags, fields, classDesc(u8())).also { handles[handle] = it }
    }
    0x7D -> {
      val handle = handles.size
      handles += null
      val interfaces = List(be(4).toInt()) { readUtf(be(2).toInt()) }
      skipAnnotation()
      ClassDesc("Proxy" + interfaces, 0x02, emptyList(), classDesc(u8())).also { handles[handle] = it }
    }
    else -> throw IllegalArgumentException("class description expected at ${pos - 1}")
  }

  private fun skipAnnotation() {
    annotation()
  }

  private fun array(): List<Any?> {
    val desc = classDesc(u8())
    val list = ArrayList<Any?>()
    handles.add(list)
    val type = desc?.name?.getOrNull(1) ?: 'L'
    repeat(be(4).toInt()) { list += primitive(type) }
    return list
  }

  private fun instance(): Any? {
    val desc = classDesc(u8())
    val result = LinkedHashMap<String, Any?>()
    result["__class"] = desc?.name
    val handle = handles.size
    handles += result
    val chain = generateSequence(desc) { it.superDesc }.toList().reversed()
    for (c in chain) {
      if (c.flags and 0x04 != 0) {
        // Externalizable: with block data the object writes blocks up to the end mark.
        result["__external"] = annotation()
        continue
      }
      for ((type, name) in c.fields) result[name] = primitive(type)
      if (c.flags and 0x01 != 0) annotation().takeIf { it.isNotEmpty() }?.let { result["__data(${c.name.substringAfterLast('.')})"] = it }
    }
    return natural(desc?.name, result).also { handles[handle] = it }
  }

  /**
   * The value of a common JDK class as plain JSON: a map, a list, a number or a text. Another class keeps its fields and
   * the data of its writeObject method.
   */
  private fun natural(name: String?, o: Map<String, Any?>): Any? {
    val data = o.entries.firstOrNull { it.key.startsWith("__data(") }?.value as? List<*>
    val items = data?.filter { it !is Block }
    return when (name) {
      "java.util.ArrayList", "java.util.LinkedList", "java.util.Vector", "java.util.ArrayDeque",
      "java.util.HashSet", "java.util.LinkedHashSet", "java.util.TreeSet", "java.util.concurrent.CopyOnWriteArrayList" ->
        items ?: (o["elementData"] as? List<*>)?.filterNotNull() ?: o
      "java.util.HashMap", "java.util.LinkedHashMap", "java.util.TreeMap", "java.util.Hashtable",
      "java.util.concurrent.ConcurrentHashMap", "java.util.IdentityHashMap", "java.util.WeakHashMap" ->
        items?.chunked(2)?.filter { it.size == 2 }?.associate { it[0].toString() to it[1] } ?: o
      "java.lang.Integer", "java.lang.Long", "java.lang.Short", "java.lang.Byte", "java.lang.Double", "java.lang.Float",
      "java.lang.Boolean", "java.lang.Character" -> o["value"]
      "java.math.BigInteger" -> bigInteger(o)?.toString() ?: o
      "java.math.BigDecimal" -> (o["intVal"] as? String)?.let { java.math.BigDecimal(java.math.BigInteger(it), o["scale"] as Int).toPlainString() } ?: o
      "java.util.UUID" -> java.util.UUID(o["mostSigBits"] as Long, o["leastSigBits"] as Long).toString()
      "java.util.Date", "java.sql.Timestamp" -> (data?.firstOrNull() as? Block)?.takeIf { it.bytes.size == 8 }
        ?.let { java.time.Instant.ofEpochMilli(java.nio.ByteBuffer.wrap(it.bytes).long).toString() } ?: o
      else -> o
    }
  }

  /** BigInteger keeps its sign and its magnitude bytes. */
  private fun bigInteger(o: Map<String, Any?>): java.math.BigInteger? {
    val signum = o["signum"] as? Int ?: return null
    val magnitude = (o["magnitude"] as? List<*>)?.map { it as Byte }?.toByteArray() ?: return null
    return java.math.BigInteger(signum, magnitude)
  }

  /** Turns the block data that no class read into hex text. */
  private fun clean(v: Any?): Any? = when (v) {
    is Block -> ValueFormats.hex(v.bytes)
    is Map<*, *> -> v.entries.associate { it.key.toString() to clean(it.value) }
    is List<*> -> v.map(::clean)
    else -> v
  }

  /** The data of a `writeObject` method, up to the end of the block data. */
  private fun annotation(): List<Any?> {
    val items = mutableListOf<Any?>()
    while (true) {
      val tc = u8()
      if (tc == 0x78) return items
      items += if (tc == 0x77) Block(bytes(u8())) else if (tc == 0x7A) Block(bytes(be(4).toInt())) else obj(tc)
    }
  }

  private fun primitive(type: Char): Any? = when (type) {
    'B' -> be(1).toByte()
    'C' -> be(2).toInt().toChar().toString()
    'D' -> java.lang.Double.longBitsToDouble(be(8))
    'F' -> java.lang.Float.intBitsToFloat(be(4).toInt())
    'I' -> be(4).toInt()
    'J' -> be(8)
    'S' -> be(2).toShort()
    'Z' -> u8() != 0
    'L', '[' -> obj()
    else -> throw IllegalArgumentException("unknown field type '$type'")
  }

  /** Java writes modified UTF-8. It differs from UTF-8 only for the zero char and the chars above U+FFFF. */
  private fun readUtf(n: Int): String = String(bytes(n), Charsets.UTF_8)
}

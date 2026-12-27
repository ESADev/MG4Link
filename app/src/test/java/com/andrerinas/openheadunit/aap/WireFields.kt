package com.andrerinas.openheadunit.aap

import com.google.protobuf.ByteString
import com.google.protobuf.CodedInputStream
import com.google.protobuf.WireFormat

/**
 * Lightweight wire-format inspector for unit tests under protobuf-javalite
 * (replaces UnknownFieldSet.parseFrom in wire-level assertions).
 */
class WireFields private constructor(private val fields: Map<Int, Field>) {
    class Field(
        val varintList: List<Long> = emptyList(),
        val lengthDelimitedList: List<ByteString> = emptyList(),
    )

    fun hasField(number: Int): Boolean = fields.containsKey(number)
    fun getField(number: Int): Field = fields[number] ?: Field()
    fun asMap(): Map<Int, Field> = fields

    companion object {
        fun parseFrom(bytes: ByteArray): WireFields = parse(CodedInputStream.newInstance(bytes))
        fun parseFrom(bytes: ByteString): WireFields = parse(bytes.newCodedInput())

        private fun parse(input: CodedInputStream): WireFields {
            val varints = LinkedHashMap<Int, MutableList<Long>>()
            val delimited = LinkedHashMap<Int, MutableList<ByteString>>()
            val keys = LinkedHashSet<Int>()
            while (true) {
                val tag = input.readTag()
                if (tag == 0) break
                val fieldNumber = WireFormat.getTagFieldNumber(tag)
                val wireType = WireFormat.getTagWireType(tag)
                keys.add(fieldNumber)
                when (wireType) {
                    WireFormat.WIRETYPE_VARINT -> varints.getOrPut(fieldNumber) { mutableListOf() }.add(input.readRawVarint64())
                    WireFormat.WIRETYPE_FIXED64 -> input.readRawLittleEndian64()
                    WireFormat.WIRETYPE_LENGTH_DELIMITED -> delimited.getOrPut(fieldNumber) { mutableListOf() }.add(input.readBytes())
                    WireFormat.WIRETYPE_FIXED32 -> input.readRawLittleEndian32()
                    else -> input.skipField(tag)
                }
            }
            val map = keys.associateWith { k ->
                Field(
                    varintList = varints[k] ?: emptyList(),
                    lengthDelimitedList = delimited[k] ?: emptyList(),
                )
            }
            return WireFields(map)
        }
    }
}

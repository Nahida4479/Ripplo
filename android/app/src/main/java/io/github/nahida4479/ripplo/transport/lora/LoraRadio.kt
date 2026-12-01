package io.github.nahida4479.ripplo.transport.lora

internal interface LoraRadioListener {
    fun onFromRadio(message: ByteArray)
    fun onClosed()
}

internal interface LoraRadio {
    val id: String
    val name: String
    val link: String
    fun write(message: ByteArray)
    fun close()
}

internal class LoraFound(val id: String, val name: String, val link: String)

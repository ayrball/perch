package com.perch.cam.service

import java.util.concurrent.ConcurrentHashMap

/** Only the recording service changes hosts, on the main thread. HTTP workers can look them up. */
internal class FamilyHosts<T : Any>(
    private val start: (String, String, Int) -> T,
    private val stop: (T) -> Unit
) {
    private val hosts = ConcurrentHashMap<String, T>()
    private var endpoint: Pair<String, Int>? = null

    operator fun get(token: String): T? = hosts[token]

    fun update(address: String?, port: Int, tokens: Set<String>) {
        if (address == null) return clear()
        val next = address to port
        if (endpoint != next) clear()
        endpoint = next
        // A revoked code must not interrupt a sibling's in-progress clip download.
        for (token in hosts.keys - tokens) hosts.remove(token)?.let(stop)
        for (token in tokens) if (!hosts.containsKey(token)) hosts[token] = start(address, token, port)
    }

    fun clear() {
        val previous = hosts.values.toList()
        hosts.clear()
        endpoint = null
        previous.forEach(stop)
    }
}

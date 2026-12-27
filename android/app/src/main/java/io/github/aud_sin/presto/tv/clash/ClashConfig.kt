package io.github.aud_sin.presto.tv.clash

import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsSelection
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.measurement.family

// Ordinary DNS subset of the R01 configuration generator.
internal data class ClashConfig(val name: String, val nameserver: String) {
    fun yaml(): String = """
        mode: rule
        ipv6: true
        allow-lan: false
        dns:
          enable: true
          ipv6: true
          enhanced-mode: redir-host
          use-hosts: true
          use-system-hosts: false
          prefer-h3: false
          respect-rules: false
          default-nameserver:
            - '$nameserver'
          nameserver:
            - '$nameserver'
          fallback: []
          direct-nameserver: []
          proxy-server-nameserver: []
        clash-for-android:
          append-system-dns: false
        proxies:
          - name: Presto Direct
            type: direct
        rules:
          - MATCH,DIRECT
    """.trimIndent() + "\n"

    companion object {
        fun from(profile: DnsSelection?, serviceName: String): ClashConfig? {
            if (profile !is ResolverProfile || profile.protocol !in setOf(DnsProtocol.UDP, DnsProtocol.TCP)) return null
            val address = profile.address ?: return null
            if (address.family != profile.family || address.isAnyLocalAddress || address.isMulticastAddress ||
                address.isLoopbackAddress || address.isLinkLocalAddress || profile.endpoint != null || profile.bootstrap != null) return null
            val literal = address.hostAddress ?: return null
            if ('%' in literal) return null
            val host = if (address.family == 6) "[$literal]" else literal
            val scheme = profile.protocol.name.lowercase()
            return ClashConfig("$serviceName IPv${profile.family}", "$scheme://$host:53")
        }
    }
}

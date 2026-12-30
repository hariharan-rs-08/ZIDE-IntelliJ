package com.zoho.dzide.util

import com.intellij.openapi.diagnostic.Logger
import java.nio.file.Path

/**
 * Who is listening on a port: nobody, the Tomcat of a given server folder, or some other process.
 *
 * "Port in use" alone does not mean "my server is running": two ZIDE projects often share the default
 * 8080 / 8443, so another project's Tomcat must never make this project's server look running, be
 * stopped through it, or be force-killed by port.
 */
object PortOwnership {

    private val log = Logger.getInstance(PortOwnership::class.java)

    sealed interface Owner {
        data object Free : Owner
        /** The listener is the Tomcat whose `catalina.base` is the given server folder. */
        data object ThisServer : Owner
        /** Anything else, including a listener that could not be identified. */
        data class Other(val description: String) : Owner
    }

    /** `-Dcatalina.base=…` from a Tomcat command line (Tomcat's own scripts pass it unquoted). */
    private val CATALINA_BASE = Regex("""-Dcatalina\.base=(.+?)(?=\s+-\S|\s+org\.apache\.catalina\.|\s*$)""")

    fun ownerOf(port: Int, serverPath: String): Owner {
        if (port <= 0 || !PortUtil.isPortInUse(port)) return Owner.Free
        val pids = listeningPids(port)
        if (pids.isEmpty()) return Owner.Other("another process (could not be identified)")
        val descriptions = mutableListOf<String>()
        for (pid in pids) {
            val base = commandLineOf(pid)?.let { parseCatalinaBase(it) }
            if (base != null && samePath(base, serverPath)) return Owner.ThisServer
            descriptions += if (base != null) "Tomcat at $base (pid $pid)" else "process $pid"
        }
        return Owner.Other(descriptions.joinToString(", "))
    }

    /** True only when [port] is held by this server's Tomcat. */
    fun isOwnedBy(port: Int, serverPath: String): Boolean = ownerOf(port, serverPath) == Owner.ThisServer

    /**
     * PIDs listening on [port] that are this server's Tomcat — the only ones the plugin may force-kill.
     * Clients merely connected to the port (browsers, curl, the IDE) and other servers are excluded.
     */
    fun ownedListenerPids(port: Int, serverPath: String): List<String> =
        if (port <= 0) emptyList()
        else listeningPids(port).filter { pid ->
            commandLineOf(pid)?.let { parseCatalinaBase(it) }?.let { samePath(it, serverPath) } == true
        }

    internal fun parseCatalinaBase(commandLine: String): String? =
        CATALINA_BASE.find(commandLine)?.groupValues?.get(1)?.trim()?.trim('"', '\'')?.takeIf { it.isNotEmpty() }

    internal fun samePath(a: String, b: String): Boolean = canonical(a) == canonical(b)

    private fun canonical(path: String): String = try {
        Path.of(path).toRealPath().toString()
    } catch (_: Exception) {
        Path.of(path).toAbsolutePath().normalize().toString()
    }.trimEnd('/')

    private fun listeningPids(port: Int): List<String> = try {
        ProcessUtil.executeCapturing(
            listOf("lsof", "-nP", "-iTCP:$port", "-sTCP:LISTEN", "-t"),
            timeoutMs = 5000
        ).stdout.lines().map { it.trim() }.filter { it.isNotEmpty() && it.all(Char::isDigit) }.distinct()
    } catch (e: Exception) {
        log.debug("lsof failed for port $port: ${e.message}")
        emptyList()
    }

    private fun commandLineOf(pid: String): String? = try {
        ProcessUtil.executeCapturing(listOf("ps", "-ww", "-o", "command=", "-p", pid), timeoutMs = 5000)
            .stdout.trim().takeIf { it.isNotEmpty() }
    } catch (e: Exception) {
        log.debug("ps failed for pid $pid: ${e.message}")
        null
    }
}

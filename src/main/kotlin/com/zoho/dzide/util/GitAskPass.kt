package com.zoho.dzide.util

import java.nio.file.Files
import java.nio.file.Path

/**
 * Supplies explicit credentials to git through the GIT_ASKPASS protocol without storing them:
 * a temporary script echoes `DZIDE_GIT_USER` / `DZIDE_GIT_PASS` from the child-process environment.
 * Callers pair it with `-c credential.helper=` so a stale keychain entry cannot win.
 */
object GitAskPass {

    const val ENV_USER = "DZIDE_GIT_USER"
    const val ENV_PASS = "DZIDE_GIT_PASS"

    /** Temporary executable script that prints username/password for git's GIT_ASKPASS protocol. */
    fun createScript(): Path {
        val script = Files.createTempFile("dzide-git-askpass-", ".sh")
        val content = """
            #!/bin/sh
            case "${'$'}1" in
              *Username*|*username*) printf '%s\n' "${'$'}$ENV_USER" ;;
              *) printf '%s\n' "${'$'}$ENV_PASS" ;;
            esac
        """.trimIndent() + "\n"
        Files.writeString(script, content)
        try {
            Files.setPosixFilePermissions(
                script,
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")
            )
        } catch (_: UnsupportedOperationException) {
            script.toFile().setExecutable(true, true)
        }
        return script
    }

    /** Adds the askpass variables for [user]/[password] to [env]. */
    fun applyTo(env: MutableMap<String, String>, script: Path, user: String, password: String) {
        env["GIT_ASKPASS"] = script.toString()
        env[ENV_USER] = user
        env[ENV_PASS] = password
    }

    fun deleteQuietly(script: Path?) {
        if (script == null) return
        try {
            Files.deleteIfExists(script)
        } catch (_: Exception) {
        }
    }
}

package com.zoho.dzide.zide

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.zoho.dzide.util.NotificationUtil
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Hardcoded deployment config patches (interim until data-driven Replacer).
 *
 * Patches:
 * 1. configuration.properties — DB driver, URL, port, vendor, credentials, schema, http.port
 * 2. persistence-configurations.xml — DBName, DSAdapter, StartDBServer
 * 3. security-properties.xml — IAM server, service name, logout page
 * 4. server.xml — Context, shutdown port, deployOnStartup, HTTP Connector port; HTTPS connectors that
 *    install.xml / server.xml already provide are fixed by [HttpsConnectorFixer] (never added)
 * 5. web.xml — JSP servlet for dynamic compilation
 *
 * Does NOT download or overwrite sas.keystore (App. Server container owns it) and holds no keystore password.
 */
object DeploymentConfigPatcher {

    private val log = Logger.getInstance(DeploymentConfigPatcher::class.java)

    data class PatchContext(
        val deploymentFolder: String,
        val parentService: String,
        val iamServer: String?,
        val iamServiceName: String?,
        val hostName: String?,
        val httpPort: String? = null,
        val httpsPort: String?,
        val dbType: String?,
        val dbName: String?,
        val dbUser: String?,
        val dbPass: String?,
        val dbHost: String?,
        val schemaName: String?,
        /** `{deploymentFolder}/{deploy.folder.basepath}` — see [com.zoho.dzide.parser.PathResolver.resolveTomcatHome]. */
        val tomcatHome: String = Path.of(deploymentFolder, "AdventNet", "Sas", "tomcat").toString(),
        /** service.xml `ZIDE.TOMCAT_VERSION` (e.g. `10.1.63.0`); null → read from catalina.jar. */
        val tomcatVersion: String? = null
    ) {
        val isPgsql: Boolean get() = dbType?.uppercase() == "PGSQL"
    }

    data class PatchResult(
        val serverXmlPatched: Boolean = false,
        val webXmlPatched: Boolean = false,
        val persistencePatched: Boolean = false,
        val securityPatched: Boolean = false,
        val configPropertiesPatched: Boolean = false,
        val skipped: Boolean = false,
        /** Secret-free descriptions of HTTPS connector fixes ("WARNING:" prefix = Tomcat won't open the port). */
        val httpsActions: List<String> = emptyList(),
        val keystoreMissing: Boolean = false,
        val errors: List<String> = emptyList()
    )

    fun patchAll(ctx: PatchContext, project: Project? = null): PatchResult {
        val errors = mutableListOf<String>()

        // No .orig restore (can wipe SSL). Fix existing HTTPS connector(s), then Context / Host patches.
        val https = try {
            fixHttpsConnectors(ctx, project)
        } catch (e: Exception) {
            errors.add("HTTPS connector: ${e.message}")
            HttpsFix(emptyList(), false)
        }
        val serverXmlOk = try {
            patchServerXml(ctx)
        } catch (e: Exception) {
            errors.add("server.xml: ${e.message}")
            false
        }

        val webXmlOk = try { patchWebXml(ctx) } catch (e: Exception) { errors.add("web.xml: ${e.message}"); false }
        val persistenceOk = try { patchPersistenceConfig(ctx) } catch (e: Exception) { errors.add("persistence-configurations.xml: ${e.message}"); false }
        val securityOk = try { patchSecurityProperties(ctx) } catch (e: Exception) { errors.add("security-properties.xml: ${e.message}"); false }
        val configPropsOk = try { patchConfigurationProperties(ctx) } catch (e: Exception) { errors.add("configuration.properties: ${e.message}"); false }

        return PatchResult(
            serverXmlPatched = serverXmlOk,
            webXmlPatched = webXmlOk,
            persistencePatched = persistenceOk,
            securityPatched = securityOk,
            configPropertiesPatched = configPropsOk,
            skipped = false,
            httpsActions = https.actions,
            keystoreMissing = https.keystoreMissing,
            errors = errors
        )
    }

    data class HttpsFix(val actions: List<String>, val keystoreMissing: Boolean)

    /**
     * Runs [HttpsConnectorFixer] on `conf/server.xml.orig` and `conf/server.xml` (whichever exist).
     * Tomcat version: [PatchContext.tomcatVersion], else catalina.jar. [HttpsFix.keystoreMissing] is true
     * when a remaining SSL connector points at a keystore file that is not there.
     */
    fun fixHttpsConnectors(ctx: PatchContext, project: Project? = null): HttpsFix {
        val conf = Path.of(ctx.tomcatHome, "conf")
        val version = ctx.tomcatVersion?.takeIf { it.isNotBlank() } ?: readTomcatServerNumber(ctx.tomcatHome)
        val actions = mutableListOf<String>()
        val keystores = mutableSetOf<String>()
        for (name in listOf("server.xml.orig", "server.xml")) {
            val file = conf.resolve(name).toFile()
            if (!file.isFile) continue
            val result = HttpsConnectorFixer.fix(file, ctx.httpsPort, version)
            actions += result.actions
            keystores += result.keystoreFiles
        }
        val missing = keystores.filter { !resolveKeystore(ctx.tomcatHome, it).exists() }
        if (missing.isNotEmpty()) {
            val msg = "Keystore ${missing.joinToString(", ")} not found in Tomcat — HTTPS will fail. " +
                "App. Server container must ship the keystore."
            log.warn(msg)
            if (project != null) NotificationUtil.warn(project, msg)
        }
        actions.forEach { log.info(it) }
        return HttpsFix(actions, missing.isNotEmpty())
    }

    /** Keystore paths in server.xml are relative to CATALINA_BASE and may use `${catalina.base}`. */
    private fun resolveKeystore(tomcatHome: String, file: String): Path {
        val expanded = file.replace("\${catalina.base}", tomcatHome).replace("\${catalina.home}", tomcatHome)
        val path = Path.of(expanded)
        return if (path.isAbsolute) path else Path.of(tomcatHome).resolve(path)
    }

    /** `server.number` from `{tomcatHome}/lib/catalina.jar` (e.g. `10.1.34.0`), or null when unreadable. */
    internal fun readTomcatServerNumber(tomcatHome: String): String? {
        val jar = Path.of(tomcatHome, "lib", "catalina.jar")
        if (!jar.exists()) return null
        return try {
            java.util.jar.JarFile(jar.toFile()).use { jf ->
                val entry = jf.getEntry("org/apache/catalina/util/ServerInfo.properties") ?: return null
                val props = java.util.Properties()
                jf.getInputStream(entry).use { props.load(it) }
                props.getProperty("server.number")?.takeIf { it.isNotBlank() }
            }
        } catch (e: Exception) {
            log.debug("Could not read Tomcat version from $jar: ${e.message}")
            null
        }
    }

    /** True only for Tomcat 7.x / 8.0.x (no SSLHostConfig). Unknown version → false (modern form). */
    internal fun usesLegacySslAttributes(serverNumber: String?): Boolean {
        val parts = serverNumber?.split('.')?.mapNotNull { it.trim().toIntOrNull() } ?: return false
        val major = parts.getOrNull(0) ?: return false
        val minor = parts.getOrNull(1) ?: 0
        return major < 8 || (major == 8 && minor == 0)
    }

    fun patchServerXml(ctx: PatchContext): Boolean {
        val serverXml = Path.of(ctx.tomcatHome, "conf", "server.xml")
        if (!serverXml.exists()) return false

        var content = serverXml.readText()
        var modified = false

        if (!content.contains("<Context ")) {
            val hostCloseTag = "</Host>"
            val contextElement = """<Context docBase="${ctx.parentService}" path="/" reloadable="true"/>"""
            content = content.replace(hostCloseTag, "$contextElement$hostCloseTag")
            modified = true
        }

        if (content.contains("""reloadable="false"""")) {
            content = content.replace("""reloadable="false"""", """reloadable="true"""")
            modified = true
        }

        val shutdownPortRegex = Regex("""<Server\s([^>]*?)port="-1"([^>]*?)>""")
        if (shutdownPortRegex.containsMatchIn(content)) {
            content = shutdownPortRegex.replace(content) { match ->
                """<Server ${match.groupValues[1]}port="9285"${match.groupValues[2]}>"""
            }
            modified = true
        }

        if (content.contains("<Host ") && !content.contains("deployOnStartup=")) {
            content = content.replace(Regex("""(<Host\s[^>]*?)(\s*>)"""), "$1 deployOnStartup=\"false\"$2")
            modified = true
        }

        val httpPort = ctx.httpPort?.takeIf { it.isNotBlank() }
        if (httpPort != null) {
            // Prefer non-SSL HTTP Connector only — do not rewrite SSL connectors.
            val httpConnectorRegex = Regex(
                """(<Connector\b(?![^>]*SSLEnabled)[^>]*\bport=")(\d+)(")""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
            )
            if (httpConnectorRegex.containsMatchIn(content)) {
                val newContent = httpConnectorRegex.replaceFirst(content, "$1$httpPort$3")
                if (newContent != content) {
                    content = newContent
                    modified = true
                }
            }
        }

        if (modified) serverXml.writeText(content)
        return modified
    }

    private const val JSP_SERVLET_MARKER =
        "<!-- DEFAULT JSP SERVLET AND ITS MAPPING ADDED BY ZIDE TO ENABLE DYNAMIC JSP COMPILATION FOR DEVELOPMENT SETUP -->"

    private const val JSP_SERVLET_BLOCK = """       
       
$JSP_SERVLET_MARKER       
       
<servlet>       
        <servlet-name>jsp</servlet-name>       
        <servlet-class>org.apache.jasper.servlet.JspServlet</servlet-class>       
        <init-param>       
            <param-name>fork</param-name>       
            <param-value>false</param-value>       
        </init-param>
        <init-param>       
            <param-name>xpoweredBy</param-name>       
            <param-value>false</param-value>       
        </init-param>       
        <load-on-startup>3</load-on-startup>       
</servlet>       
       
<servlet-mapping>       
        <servlet-name>jsp</servlet-name>       
        <url-pattern>*.jsp</url-pattern>       
        <url-pattern>*.jspx</url-pattern>       
</servlet-mapping>
       
       
$JSP_SERVLET_MARKER"""

    fun patchWebXml(ctx: PatchContext): Boolean {
        val webXml = Path.of(ctx.tomcatHome, "conf", "web.xml")
        if (!webXml.exists()) return false

        var content = webXml.readText()
        if (content.contains(JSP_SERVLET_MARKER)) return false

        val servletDefsComment = "Built In Servlet Definitions"
        val idx = content.indexOf(servletDefsComment)
        if (idx == -1) return false

        val commentEnd = content.indexOf("-->", idx)
        if (commentEnd == -1) return false
        val insertPos = commentEnd + 3

        val originalComment = content.substring(content.lastIndexOf("<!--", idx), insertPos)
        val modifiedComment = originalComment.replace(
            "Built In Servlet Definitions",
            "Built In Servlet Definitions (modified)"
        )

        content = content.substring(0, content.lastIndexOf("<!--", idx)) +
                modifiedComment + JSP_SERVLET_BLOCK +
                content.substring(insertPos)

        webXml.writeText(content)
        return true
    }

    /**
     * Patches configuration.properties with DB-vendor-specific values.
     * Replicates Eclipse's pgsql_replace.xml / mysql_replace.xml logic.
     */
    fun patchConfigurationProperties(ctx: PatchContext): Boolean {
        val webappDir = Path.of(ctx.tomcatHome, "webapps", ctx.parentService)
        val configProps = webappDir.resolve("WEB-INF").resolve("conf").resolve("configuration.properties")
        if (!configProps.exists()) return false

        var content = configProps.readText()
        var modified = false

        val replacements: Map<String, String> = if (ctx.isPgsql) {
            mapOf(
                "db.drivername" to "org.postgresql.Driver",
                "db.username" to (ctx.dbUser ?: "root"),
                "db.password" to (ctx.dbPass ?: ""),
                "db.url" to "jdbc:postgresql://\$host:\$port/\$dbName?charSet=UNICODE",
                "db.port" to "5432",
                "db.schemaname" to (ctx.schemaName ?: "jbossdb"),
                "db.name" to (ctx.dbName ?: "postgres"),
                "db.vendor.name" to "postgres",
                "sas.dbserver.name" to "POSTGRES"
            )
        } else {
            mapOf(
                "db.drivername" to "org.gjt.mm.mysql.Driver",
                "db.username" to (ctx.dbUser ?: "root"),
                "db.password" to (ctx.dbPass ?: ""),
                "db.url" to "jdbc:mysql://\$host:\$port/\$dbName?",
                "db.port" to "3306",
                "db.schemaname" to (ctx.schemaName ?: "jbossdb"),
                "db.name" to "mysql",
                "db.vendor.name" to "mysql",
                "sas.dbserver.name" to "MYSQL"
            )
        }

        for ((key, value) in replacements) {
            val regex = Regex("""(?m)^(${Regex.escape(key)}=).*$""")
            if (regex.containsMatchIn(content)) {
                val newContent = regex.replace(content, "$1${Regex.escapeReplacement(value)}")
                if (newContent != content) {
                    content = newContent
                    modified = true
                }
            } else if (key == "db.password") {
                content += "\n$key=$value"
                modified = true
            }
        }

        val httpPort = ctx.httpPort?.takeIf { it.isNotBlank() }
        if (httpPort != null) {
            val httpPortRegex = Regex("""(?m)^(http\.port=).*$""")
            if (httpPortRegex.containsMatchIn(content)) {
                val newContent = httpPortRegex.replace(content, "$1$httpPort")
                if (newContent != content) {
                    content = newContent
                    modified = true
                }
            }
        }

        if (modified) configProps.writeText(content)
        return modified
    }

    /**
     * Patches persistence-configurations.xml:
     * - DBName: "postgres" for PGSQL, "mysql" for MYSQL
     * - DSAdapter: "saspg" for PGSQL, "sas" for MYSQL
     * - StartDBServer: "false"
     */
    fun patchPersistenceConfig(ctx: PatchContext): Boolean {
        val webappDir = Path.of(ctx.tomcatHome, "webapps", ctx.parentService)
        val persistenceXml = webappDir.resolve("WEB-INF").resolve("conf").resolve("Persistence")
            .resolve("persistence-configurations.xml")
        if (!persistenceXml.exists()) return false

        var content = persistenceXml.readText()
        var modified = false

        val dbNameValue = if (ctx.isPgsql) "postgres" else "mysql"
        val dbNameRegex = Regex("""(<configuration\s+name="DBName"\s+value=")[^"]*("/)""")
        if (dbNameRegex.containsMatchIn(content)) {
            val newContent = dbNameRegex.replace(content, "$1$dbNameValue$2")
            if (newContent != content) { content = newContent; modified = true }
        }

        val dsAdapterValue = if (ctx.isPgsql) "saspg" else "sas"
        val dsAdapterRegex = Regex("""(<configuration\s+name="DSAdapter"\s+value=")[^"]*("\s*/>)""")
        val firstMatch = dsAdapterRegex.find(content)
        if (firstMatch != null && !firstMatch.value.contains("value=\"$dsAdapterValue\"")) {
            content = content.replaceFirst(dsAdapterRegex, "$1$dsAdapterValue$2")
            modified = true
        }

        val startDbRegex = Regex("""(<configuration\s+name="StartDBServer"\s+value=")[^"]*("/)""")
        if (startDbRegex.containsMatchIn(content)) {
            val newContent = startDbRegex.replace(content, "\$1false$2")
            if (newContent != content) { content = newContent; modified = true }
        }

        if (modified) persistenceXml.writeText(content)
        return modified
    }

    fun patchSecurityProperties(ctx: PatchContext): Boolean {
        val webappDir = Path.of(ctx.tomcatHome, "webapps", ctx.parentService)
        val securityXml = webappDir.resolve("WEB-INF").resolve("security-properties.xml")
        if (!securityXml.exists()) return false

        var content = securityXml.readText()
        var modified = false

        if (ctx.iamServer != null) {
            val iamRegex = Regex("""(<property\s+name="com\.adventnet\.iam\.internal\.server"\s+value=")[^"]*("/)""")
            if (iamRegex.containsMatchIn(content)) {
                content = iamRegex.replace(content, "$1${Regex.escapeReplacement(ctx.iamServer)}$2")
                modified = true
            }
        }

        if (ctx.iamServiceName != null) {
            val serviceNameRegex = Regex("""(<property\s+name="service\.name"\s+value=")[^"]*("/)""")
            if (serviceNameRegex.containsMatchIn(content)) {
                content = serviceNameRegex.replace(content, "$1${ctx.iamServiceName}$2")
                modified = true
            }
            val securityNameRegex = Regex("""(<security\s[^>]*?name=")[^"]*("[^>]*>)""")
            if (securityNameRegex.containsMatchIn(content)) {
                content = securityNameRegex.replace(content, "$1${ctx.iamServiceName}$2")
                modified = true
            }
        }

        if (ctx.hostName != null && ctx.httpsPort != null && ctx.iamServiceName != null) {
            val logoutUrl = "https://${ctx.hostName}:${ctx.httpsPort}/logout?servicename=${ctx.iamServiceName}"
            val logoutRegex = Regex("""(<property\s+name="logout\.page"\s+value=")[^"]*("/)""")
            if (logoutRegex.containsMatchIn(content)) {
                content = logoutRegex.replace(content, "$1${Regex.escapeReplacement(logoutUrl)}$2")
                modified = true
            }
        }

        if (modified) securityXml.writeText(content)
        return modified
    }

    fun buildPatchContext(
        serviceProps: Map<String, String>,
        zideProps: Map<String, String>,
        tomcatHome: String? = null
    ): PatchContext? {
        val deploymentFolder = serviceProps["ZIDE.DEPLOYMENT_FOLDER"] ?: return null
        val parentService = serviceProps["ZIDE.PARENT_SERVICE"] ?: return null
        val base = PatchContext(
            deploymentFolder = deploymentFolder,
            parentService = parentService,
            iamServer = zideProps["ZIDE.IAM_SERVER"],
            iamServiceName = zideProps["ZIDE.IAM_SERVICENAME"],
            hostName = zideProps["ZIDE.HOST_NAME"],
            httpPort = zideProps["ZIDE.HTTP_PORT"] ?: serviceProps["ZIDE.HTTP_PORT"],
            httpsPort = zideProps["ZIDE.HTTPS_PORT"],
            dbType = zideProps["ZIDE_DB_TYPE"],
            dbName = zideProps["ZIDE_DB_NAME"],
            dbUser = zideProps["ZIDE_DB_USER"],
            dbPass = zideProps["ZIDE_DB_PASS"],
            dbHost = zideProps["ZIDE_DB_HOST"],
            schemaName = zideProps["ZIDE.SCHEMA_NAME"],
            tomcatVersion = serviceProps["ZIDE.TOMCAT_VERSION"]?.trim()?.ifEmpty { null }
        )
        return if (tomcatHome.isNullOrBlank()) base else base.copy(tomcatHome = tomcatHome)
    }

    /**
     * Eclipse createTomcatSetup: `conf/server.xml.orig` (already processed by install.xml) becomes
     * `conf/server.xml`. Context / shutdown port are applied afterwards by [patchServerXml].
     * Returns false when there is no `.orig` to rebuild from.
     */
    fun rebuildServerXmlFromOrig(ctx: PatchContext): Boolean {
        val confDir = Path.of(ctx.tomcatHome, "conf")
        val orig = confDir.resolve("server.xml.orig")
        if (!orig.exists()) return false
        Files.copy(orig, confDir.resolve("server.xml"), StandardCopyOption.REPLACE_EXISTING)
        return true
    }

    /**
     * Eclipse LaunchUtil.doReplacer semantics: replace when DO_REPLACE is missing/"false",
     * or when [forceEveryStart] is true. After a successful run, callers should set DO_REPLACE=true.
     */
    fun shouldReplace(serviceProps: Map<String, String>, forceEveryStart: Boolean = false): Boolean {
        if (forceEveryStart) return true
        val replaceVal = serviceProps["ZIDE.DO_REPLACE"]
        return replaceVal.isNullOrBlank() || replaceVal.equals("false", ignoreCase = true)
    }
}

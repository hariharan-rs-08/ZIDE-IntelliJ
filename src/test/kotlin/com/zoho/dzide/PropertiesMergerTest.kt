package com.zoho.dzide

import com.zoho.dzide.config.replacer.InstallPropertiesReplacer
import com.zoho.dzide.deploysync.PropertiesMerger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PropertiesMergerTest {

    private val project = """
        # DB settings
        db.url=jdbc:postgresql://localhost/dev
        db.username=edited_by_user
        feature.flag=true
    """.trimIndent() + "\n"

    private val deployment = """
        db.url=jdbc:postgresql://host:5432/realdb
        db.username=old
        feature.flag=false
        build.only.key=from_build
        multi.line=one,\
            two,\
            three
        another.build.key : value
    """.trimIndent() + "\n"

    @Test
    fun projectValuesWinAndDeploymentOnlyKeysAreKept() {
        val merged = PropertiesMerger.merge(project, deployment)
        assertTrue(merged.startsWith(project.trimEnd()))
        assertTrue(merged.contains("db.username=edited_by_user"))
        assertFalse(merged.contains("db.username=old"))
        assertTrue(merged.contains(PropertiesMerger.MARKER))
        assertTrue(merged.contains("build.only.key=from_build"))
        assertTrue(merged.contains("multi.line=one,\\\n    two,\\\n    three"))
        assertTrue(merged.contains("another.build.key : value"))
        assertEquals(
            listOf("build.only.key", "multi.line", "another.build.key"),
            PropertiesMerger.deploymentOnlyKeys(project, deployment)
        )
    }

    @Test
    fun repeatedMergeDoesNotDuplicateMarkerBlock() {
        val first = PropertiesMerger.merge(project, deployment)
        val second = PropertiesMerger.merge(project, first)
        assertEquals(first, second)
        assertEquals(1, Regex(Regex.escape(PropertiesMerger.MARKER)).findAll(second).count())
    }

    @Test
    fun keyAddedToProjectLeavesMarkerBlock() {
        val first = PropertiesMerger.merge(project, deployment)
        val projectWithKey = project + "build.only.key=now_in_project\n"
        val second = PropertiesMerger.merge(projectWithKey, first)
        assertTrue(second.contains("build.only.key=now_in_project"))
        assertFalse(second.contains("build.only.key=from_build"))
    }

    @Test
    fun noDeploymentOnlyKeysReturnsProjectTextUnchanged() {
        assertEquals(project, PropertiesMerger.merge(project, "db.url=x\nfeature.flag=1\n"))
    }

    @Test
    fun keyParsingFollowsPropertiesRules() {
        assertEquals("a.b", PropertiesMerger.parseKey("a.b=1"))
        assertEquals("a.b", PropertiesMerger.parseKey("a.b : 1"))
        assertEquals("a.b", PropertiesMerger.parseKey("a.b 1"))
        assertEquals("a=b", PropertiesMerger.parseKey("a\\=b=1"))
    }

    @Test
    fun installPropertiesOnlyFileTouchesOnlyThatTarget() {
        val root = Files.createTempDirectory("dzide-replacer").toFile()
        try {
            val conf = File(root, "webapps/app/WEB-INF/conf").apply { mkdirs() }
            val target = File(conf, "configuration.properties").apply { writeText("db.name=placeholder\n") }
            val other = File(conf, "other.properties").apply { writeText("db.name=placeholder\n") }
            val installProps = File(root, "install.properties").apply {
                writeText(
                    "webapps/app/WEB-INF/conf/configuration.properties#+#text#+#db.name=.*#+#db.name={ZIDE_DB_NAME}\n" +
                        "webapps/app/WEB-INF/conf/other.properties#+#text#+#db.name=.*#+#db.name={ZIDE_DB_NAME}\n"
                )
            }
            val touched = InstallPropertiesReplacer.apply(
                installProps, root.absolutePath, mapOf("ZIDE_DB_NAME" to "realdb"), onlyFile = target
            )
            assertEquals(1, touched)
            assertEquals("db.name=realdb\n", target.readText())
            assertEquals("db.name=placeholder\n", other.readText())
        } finally {
            root.deleteRecursively()
        }
    }
}

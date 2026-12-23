package com.zoho.dzide

import com.zoho.dzide.model.TomcatServer
import com.zoho.dzide.parser.ModuleZidePropsParser
import com.zoho.dzide.tomcat.PreLaunchHookRunner
import com.zoho.dzide.tomcat.PreLaunchHookRunner.Plan
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PreLaunchHookTest {

    private lateinit var root: File
    private lateinit var project: File
    private lateinit var zideFolder: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("prelaunch-hook").toFile()
        project = File(root, "accounts").apply { mkdirs() }
        zideFolder = File(root, "zide")
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun writeZideProperties(content: String, moduleDir: String = "zohoaccounts"): File =
        File(zideFolder, "deployment/$moduleDir/M19/Zide.properties").apply {
            parentFile.mkdirs()
            writeText(content)
        }

    private fun writeBuildXml(): File =
        File(project, ".zide_resources/zide_build/build.xml").apply {
            parentFile.mkdirs()
            writeText("<project name=\"zide\" default=\"clone\"><target name=\"clone\"/></project>\n")
        }

    private fun server(propsPath: String? = null) = TomcatServer(
        path = File(root, "deployment/AdventNet/Sas/tomcat").path,
        zideFolderPath = zideFolder.path,
        repositoryModuleDir = "zohoaccounts",
        deployType = "M19",
        zidePropertiesPath = propsPath
    )

    private val serviceProps = mapOf(
        "ZIDE.PARENT_SERVICE" to "accounts",
        "ZIDE.DEPLOYMENT_FOLDER" to "/d/accounts",
        "REPOSITORY_PATH" to "/should/not/be/duplicated"
    )

    private fun plan(server: TomcatServer, antHome: String? = "/opt/ant") =
        PreLaunchHookRunner.plan(server, project.path, project.path, serviceProps, antHome)

    @Test
    fun parsesTargetLists() {
        assertEquals(listOf("startuphooks"), ModuleZidePropsParser.parseTargetList("startuphooks"))
        assertEquals(listOf("a", "b"), ModuleZidePropsParser.parseTargetList(" a, ,b ,"))
        assertTrue(ModuleZidePropsParser.parseTargetList(null).isEmpty())
        assertTrue(ModuleZidePropsParser.parseTargetList("  ").isEmpty())
    }

    @Test
    fun parserReadsPreLaunchKeyAndIgnoresCommentedLine() {
        val active = writeZideProperties("hooks.preservicelaunch.all.calltasks=startuphooks,prelaunchhook\n", "svc1")
        assertEquals(
            "startuphooks,prelaunchhook",
            ModuleZidePropsParser.readModuleZidePropsDataFromFile(active.path).preLaunchTasksRaw
        )
        val commented = writeZideProperties("#hooks.preservicelaunch.all.calltasks=pre_classfile_copy\n", "svc2")
        assertNull(ModuleZidePropsParser.readModuleZidePropsDataFromFile(commented.path).preLaunchTasksRaw)
    }

    @Test
    fun noTargetsMeansNothingToRun() {
        assertEquals(Plan.None, plan(server()))   // no Zide.properties at all
        writeZideProperties("launch.vmarguments=-Xmx1g\n#hooks.preservicelaunch.all.calltasks=x\n")
        assertEquals(Plan.None, plan(server()))
    }

    @Test
    fun blockedWhenBuildXmlMissing() {
        writeZideProperties("hooks.preservicelaunch.all.calltasks=startuphooks\n")
        val p = plan(server())
        assertTrue(p is Plan.Blocked)
        assertEquals(listOf("startuphooks"), (p as Plan.Blocked).targets)
        assertTrue(p.reason.contains("build.xml not found"))
    }

    @Test
    fun blockedWhenAntMissing() {
        writeZideProperties("hooks.preservicelaunch.all.calltasks=startuphooks\n")
        writeBuildXml()
        val p = plan(server(), antHome = null)
        assertTrue(p is Plan.Blocked)
        assertTrue((p as Plan.Blocked).reason.contains("ANT not found"))
    }

    @Test
    fun readyPlanUsesZideBuildXmlAndServiceProps() {
        writeZideProperties("hooks.preservicelaunch.all.calltasks=startuphooks, prelaunchhook\n")
        val buildXml = writeBuildXml()

        val p = plan(server()) as Plan.Ready

        assertEquals(listOf("startuphooks", "prelaunchhook"), p.targets)
        assertEquals(buildXml.path, p.buildXml)
        assertEquals(buildXml.parent, p.buildBaseDir)
        assertEquals(project.path, p.repositoryPath)
        assertEquals(server().path, p.deploymentPath)
        assertEquals("accounts", p.parentService)
        assertTrue(p.antExec.endsWith("/opt/ant/bin/ant"))
        assertEquals("/d/accounts", p.extraProps["ZIDE.DEPLOYMENT_FOLDER"])
        assertFalse(p.extraProps.containsKey("REPOSITORY_PATH"))
        assertFalse(p.extraProps.containsKey("ZIDE.PARENT_SERVICE"))
    }

    @Test
    fun storedZidePropertiesPathWithProjectDirMacroWins() {
        val props = File(project, "custom/Zide.properties").apply {
            parentFile.mkdirs()
            writeText("hooks.preservicelaunch.all.calltasks=fromstored\n")
        }
        writeBuildXml()
        val p = plan(server(propsPath = "\$PROJECT_DIR\$/custom/Zide.properties")) as Plan.Ready
        assertEquals(listOf("fromstored"), p.targets)
        assertEquals(props.path, PreLaunchHookRunner.resolveZidePropertiesPath(server("\$PROJECT_DIR\$/custom/Zide.properties"), project.path))
    }
}

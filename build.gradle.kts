plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.2.0"
    id("org.jetbrains.intellij.platform") version "2.16.0"
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

repositories {
    maven { url = uri("https://cache-redirector.jetbrains.com/maven-central") }
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        intellijIdeaCommunity(providers.gradleProperty("platformVersion").get())
        bundledPlugin("com.intellij.java")
        bundledPlugin("org.jetbrains.plugins.terminal")
        pluginVerifier()
        zipSigner()
    }
    testImplementation("junit:junit:4.13.2")

    // Database drivers for reinit and DD migration
    implementation("org.postgresql:postgresql:42.7.2")
    implementation("com.mysql:mysql-connector-j:9.1.0")

    // VCS integration
    implementation("org.eclipse.jgit:org.eclipse.jgit:7.0.0.202409031743-r")
}

kotlin {
    jvmToolchain(21)
}

intellijPlatform {
    pluginConfiguration {
        id = "com.zoho.intellij.zide"
        name = providers.gradleProperty("pluginName")
        version = providers.gradleProperty("pluginVersion")
        ideaVersion {
            sinceBuild = "243"
            untilBuild = provider { null }
        }
        vendor {
            name = "Zoho"
        }
        description = """
            ZIDE is the IntelliJ plugin for day-to-day Zoho service development. It creates a service project from CMTool, runs that service on a local Tomcat, and keeps the deployed app up to date while you edit code.
            <h3>Create a project</h3>
            <p>Choose <b>File → New → Project → ZIDE</b>. Pick the service, branch, and build (a download URL or a local zip). Username and Password are filled from <b>Settings → Tools → Zide → Git</b> when those are saved; leave them blank to use your git credential helper. ZIDE clones the repository, unpacks the build, patches deployment config, and registers the Tomcat server.</p>
            <h3>Run and debug</h3>
            <p>Start, stop, restart, and debug from the <b>ZIDE</b> menu or the <b>SAS-ZIDE</b> tool window. Debug launches Tomcat with the debugger attached. <b>App Logs</b> shows the service log.</p>
            <h3>Keep the deployment current</h3>
            <ul>
                <li><b>Save</b> — Java files compile straight into the deployment. In a debug session the changed class is hot-swapped. Other files are copied across, or passed through the service ANT hooks.</li>
                <li><b>Update Deployment</b> — replace the running build from a download URL or a local zip.</li>
                <li><b>Build and Update Deployment</b> — run the project's ANT build, then deploy the zip that build produced.</li>
                <li><b>Deployment Properties</b> — set host name, IAM server, ports, and database before the next start.</li>
            </ul>
            <h3>Set up once</h3>
            <p><b>Settings → Tools → Zide</b> stores the CMTool token, Wget credentials, Git path and repository username/password, and the Zoho Repository credential. ZIDE uses these when it lists services, clones, and downloads builds.</p>
        """.trimIndent()
    }
}

tasks {
    wrapper {
        gradleVersion = "9.0"
    }

    named<Zip>("buildPlugin") {
        archiveBaseName.set("zide-intelliJ-plugin")
    }
}

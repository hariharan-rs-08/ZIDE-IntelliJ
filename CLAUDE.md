# ZIDE IntelliJ Plugin — Claude Instructions

## Project Identity

- Plugin ID: `com.zoho.dzide`
- Current Version: 0.1.10
- Language: Kotlin 2.2.0, JVM 21
- Build: Gradle 9.0 (Kotlin DSL), IntelliJ Platform Plugin 2.16.0
- Target IDE: IntelliJ IDEA 2024.3+ (Community or Ultimate)
- Build command: `./gradlew clean buildPlugin`
- Output zip: `build/distributions/zide-intelliJ-plugin-{version}.zip`
- Version defined in: `gradle.properties` (`pluginVersion`)

## Git Branch Rule

Do **not** create a new branch for this repo. When the user asks to commit, commit directly to `main`.

## Auto-Build Rule

After fixing a bug or implementing a feature, always run the Gradle build as the final step before reporting completion:

```bash
./gradlew clean buildPlugin
```

This compiles, tests, and produces the distributable zip. If the build fails, fix the errors before finishing.

## Package Structure (`src/main/kotlin/com/zoho/dzide/`)

- `DzidePlugin.kt` — ProjectActivity startup (logs init, checks ~/.wgetrc, auto-update check)
- `actions/` — AnAction classes (Start, Stop, Debug, Build, BuildAndUpdateDeployment, UpdateDeployment, AppLogs, ClearAppLogs, DeploymentProperties, Add/Edit/Remove Server, Restart, Refresh, RunHooks, CustomBuild, Uninstall)
- `tomcat/` — PreLaunchHookRunner (Zide.properties `hooks.preservicelaunch.all.calltasks`), TomcatManager (lifecycle, compiler output config, build-before-start, project libraries), TomcatServerProvider (CRUD)
- `deploysync/` — AntHookExecutor (shared `ant -f … clone -Dtarget=X` runner), DeploySyncFileCreationListener (BulkFileListener for create/move/save/delete), ResourceSyncManager (ANT hooks, hot-swap trigger, auto-resource copy, file delete sync), AntResolver, BuildOutputLocator (finds the ANT build output zip)
- `zide/` — ZideConfigParser, DeploymentConfigPatcher (server.xml, web.xml, persistence, security, HTTP port), HttpsConnectorFixer (DOM fix-up of existing HTTPS connectors), ZideConfigRepoService + ZideGitRepoSync (zide config repo clone/update), ZideSetupWizard, DeploymentPropertiesDialog
- `config/replacer/` — data-driven install.xml / install.properties Replacer at launch (Eclipse parity)
- `newproject/` — ZideProjectCreator, wizard dialogs/steps, CmToolApiClient
- `dependency/` — DependencyLinker (WEB-INF/lib project library)
- `parser/` — ModuleZidePropsParser, PathResolver (resolveWebappDirectory)
- `model/` — TomcatServer, ProjectServerMapping, ZideModels, ParserModels
- `persistence/` — TomcatServerState (dzide/tomcat-servers.xml), ZideCacheState (dzide/eclipse-zide.xml)
- `runconfig/` — TomcatConfigurationType, TomcatRunConfiguration, TomcatRunState, Editor, Options, Factory
- `toolwindow/` — TomcatToolWindowFactory, TomcatToolbar, TomcatTreeModel, TomcatTreeCellRenderer, TomcatTreePopupHandler
- `util/` — ProcessUtil, ShellUtil, PortUtil, PortOwnership (who listens on a port: free / this server's Tomcat / other), NotificationUtil, ConsoleUtil, ZeroProxy (Zero Agent detection, launch.proxy.vmargs), ZeroProxyManager (IDE proxy apply/restore, child-process proxy env), ProtocConfig (custom protoc for ANT builds)
- `settings/` — ZideSettingsState, ZideSettingsConfigurable, CmToolConfigurable, WgetConfigurable, GitConfigurable, ZohoRepoConfigurable, PasswordFieldWithToggle
- `update/` — PluginUpdateChecker (GitHub releases auto-update)

## Key Models

- `TomcatServer` — id, name, path, status, port, debugPort, zide* fields (serviceKey, folderPath, propertiesPath, launchVmArguments, hookTasksRaw, autoResourceCopyRaw, repositoryModuleDir, deployType, runtimeProperties, buildXmlPath, buildBaseDir, antHomeResolvedPath)
- `ProjectServerMapping` — projectPath, serverId, contextPath, warFilePath

## ZIDE Configuration Files (in project)

- `.zide_resources/service.xml` — Service definitions (DEPLOYMENT_FOLDER, PARENT_SERVICE, TOMCAT_VERSION, SERVICE_KEY, REPOSITORY_MODULE_DIR, DEPLOY_TYPE, HTTP_PORT)
- `.zide_resources/zide_properties.xml` — Environment props (HOST_NAME, USER_MAIL, SCHEMA_NAME, IAM_SERVER, HTTP_PORT, HTTPS_PORT, IAM_SERVICENAME, DB_USER, DB_NAME, DB_PASS)
- `.zide_resources/repository.properties` — `repositorypath` key
- `.zide_resources/zide_build/build.xml` — ANT script for deploy-sync hooks + post-creation hook
- `.zide_resources/zide_hook/build.xml` — ANT script for pre-creation + zide module hooks

## Server Lifecycle

- **Start:** prepareLaunch (zide config repo update if Settings toggle on → pre-launch ANT hook; hook failure aborts) → configureProjectLibraries → configureCompilerOutput → buildProjectAndWait → cleanWorkDir → pre-start scripts → patchDeploymentConfigs (install.xml → server.xml.orig → server.xml → HTTPS connector fix-up → webapp copy; `Servers/` only when no .orig) → `sh catalina.sh run` with CATALINA_OPTS + JRE_HOME/JAVA_HOME
- **Java runtime:** Project SDK (owning module's SDK, else Project SDK) is mirrored into service.xml `ZIDE.PROJECT_JRE_HOME` by `ProjectJreResolver` (on project open, on `ModuleRootListener.rootsChanged` via `ProjectSdkSyncListener`, and before Start/Debug), then exported as JRE_HOME/JAVA_HOME. Blank → inherited env. Missing `bin/java` → start blocked. `tomcat/bin/setenv.sh` setting JRE_HOME/JAVA_HOME → warning (never edited)
- **Debug:** same as start but `sh catalina.sh jpda run` with JPDA_ADDRESS=*:port, then auto-attaches RemoteConfiguration; auto hot-swap enabled (no dialog)
- **Stop:** destroyProcess → fallback catalina.sh stop -force → lsof + kill -9 (only listeners whose `-Dcatalina.base` is this server's folder)
- **"Running" = this server's own Tomcat** (`TomcatManager.portOwner` / `isServerRunning` via `util/PortOwnership`: live process handle, else the port's listener has `catalina.base` = server path). Another project's Tomcat on the same port is never treated as running, stopped or killed: Start/Debug refuse with "Port N is in use by …"; Deployment Properties stays editable with a warning (read-only only while this server runs); `server.port` follows `ZIDE.HTTP_PORT` (synced on save and before Start/Debug)
- **Dispose:** on IDE quit, all processes destroyed + force-kill by port

## Deploy Sync (VFS events via BulkFileListener)

- `.java` → IntelliJ auto-build compiles directly to WEB-INF/classes/ (compiler output redirected) → triggerHotSwap if debug session active → Tomcat reloadable=true detects changes in run mode
- Other file save (VFileContentChangeEvent) → match auto-copy mappings → copy files → match hook task mappings → run ANT targets (Eclipse `ModifiedResourceProcessor` order: copy, then hooks)
- Auto-copy of a `.properties` file whose deployment copy exists → `PropertiesMerger` (project entries win, deployment-only keys kept under a marker block) instead of overwrite; every copied/merged file then gets `DeployFileRepatcher` (install.xml / install.properties / DB recipe for that one file via `ConfigReplacerRunner.run(onlyFile)`, else hardcoded patcher for configuration.properties / persistence / security), regardless of DO_REPLACE
- File creation (VFileCreateEvent) → same as save: hooks + auto-copy
- File move (VFileMoveEvent) → same as save: hooks + auto-copy
- File deletion (VFileDeleteEvent, in before()) → match auto-copy mappings → delete corresponding file from deployment
- Server resolution uses project.basePath + fallback to first server (handles $PROJECT_DIR$ macro)
- DeploySyncSaveListener removed — all events handled by DeploySyncFileCreationListener

## Update Deployment Flow

1. Stop server if running
2. Copy zip to deployment folder
3. Extract zip
4. Clean Tomcat work/ directory
5. Delete old webapps/{parentService}/ directory
6. Unzip ROOT.war as {parentService} in webapps/
7. Delete *.war files
8. Run ANT hooks (precreationhook, postservicetarget, zidemodulehook)
9. Reset ZIDE.DO_REPLACE=false; apply install.xml Replacer or hardcoded DeploymentConfigPatcher; set DO_REPLACE=true

## Build and Update Deployment Flow (Ctrl+Shift+Alt+B)

1. Pre-checks on EDT: `{project}/build/` exists, ANT resolved, protoc valid (if enabled), Wget credential (mandatory), target server picked
2. `ant` in `{project}/build/` (default target) streamed into SAS-ZIDE Output (not Terminal — exit code needed); cancellable, 60 min timeout
3. Non-zero exit → stop, no deploy
4. Output zip (must be newer than build start): `build/ant.properties` `${output_dir}/${product_name}.zip` → newest zip in `output_dir` → service.xml `ZIDE.DOWNLOAD_URL` (local path only) → saved pick (`PropertiesComponent` key `dzide.buildAndUpdate.outputZip`) → file chooser (pick is saved)
5. `UpdateDeploymentAction.runDeploymentCore` (same steps as Update Deployment Flow)

## ANT Script Detection

**Update Deployment:**
- ANT Home: persisted path → ANT_HOME env → ~/.zshrc/~/.bashrc/~/.bash_profile scan
- Pre-creation hook: `{repo}/.zide_resources/zide_hook/build.xml` target=`precreationhook`
- Post-creation hook: `{repo}/.zide_resources/zide_build/build.xml` target=`postservicetarget`
- Zide module hook: `{repo}/.zide_resources/zide_hook/build.xml` target=`zidemodulehook`
- ANT command: `ant -f {build.xml} -Dbasedir={baseDir} clone -Dtarget={target} -DREPOSITORY_PATH=... -DDEPLOYMENT_PATH=... -DZIDE.PARENT_SERVICE=...`

**Start / Debug (pre-launch hook, Eclipse `preLaunchHook`):**
- Targets from Zide.properties `hooks.preservicelaunch.all.calltasks` (comma list), run in order via `{repo}/.zide_resources/zide_build/build.xml` (or stored `zideBuildXmlPath`) after the zide repo update
- Not configured → nothing runs. Configured but ANT / build.xml missing, or a target fails → error + notification, server not started

**Zide config repo (`{project parent}/zide`):**
- Git clone: `git fetch` → fast-forward only (`merge --ff-only @{u}`); skipped (local copy used) when history diverged or incoming changes touch locally edited/untracked files; never stashes, resets or commits. hg clone: `hg pull -u`
- On project open (background) and before every Start/Debug (Settings → Tools → Zide toggle, default on; 20s fetch timeout, never blocks the launch)

**Deploy Sync / Build:**
- Build action: runs `ant` in `{project}/build/` directory
- Deploy-sync hooks: uses `{repo}/.zide_resources/zide_build/build.xml` with targets from Zide.properties `hooks.resourcemodify.all.calltasks`

## Deployment Config Patching

- **Primary:** product `install.xml` / `install.properties` via `config/replacer` at start (gated by `ZIDE.DO_REPLACE` / Settings `replacerEveryStart`)
- **Fallback hardcoded patcher:**
  - server.xml: Context (reloadable=true), shutdown port, deployOnStartup=false, HTTP Connector port from ZIDE.HTTP_PORT
  - web.xml: JSP servlet + mapping for dev
  - persistence-configurations.xml: DBName=postgres, StartDBServer=false
  - security-properties.xml: IAM server, service name, logout URL
  - configuration.properties: DB driver, URL, port, vendor, credentials, http.port
- Plugin **never** downloads or overwrites `sas.keystore`, **never** adds an HTTPS Connector and holds **no** keystore password (App. Server container owns SSL; Eclipse-aligned)
- HTTPS connector fix-up (`HttpsConnectorFixer`, DOM, on server.xml.orig + server.xml after replacement, every start and in Update Deployment): Tomcat 8.5-style connector (`keystoreFile`/`keystorePass`/`sslProtocol`…) → `SSLHostConfig` + `Certificate` using the connector's own keystore attributes (Tomcat ≥ 8.5 from service.xml `ZIDE.TOMCAT_VERSION`, else catalina.jar; 7/8.0 keep the legacy form); valid nested connectors kept (only `port` → `ZIDE.HTTPS_PORT`); duplicate SSL connectors on a port removed as whole elements; plain `scheme="https"` connectors without SSL untouched; log messages carry no attribute values
- install.xml placeholders: `{ZIDE.LINE_SEPARATOR}` = system line separator (Eclipse parity), so nested multi-line connector entries apply
- Existing reloadable="false" auto-migrated to "true"

## Settings (Settings > Tools > Zide)

- CMTool: Auth Token (PasswordFieldWithToggle, stored in ZideSettingsState)
- Wget Configuration: Username + Password (PasswordSafe), writes ~/.wgetrc on Apply
- Git: Path (browse + auto-detect) + Username + Password (PasswordSafe)
- Zoho Repository: Username + Password (PasswordSafe)
- Application-level persistence in `dzide-settings.xml`
- Passwords encrypted via IntelliJ PasswordSafe
- Zide page: "Update the zide config repository before every Start/Debug" (default on; fast-forward only)
- Zide page: "Use custom protoc for ANT builds" (default off) + Protoc path (protoc executable or its bin folder; mandatory when enabled — Apply refused otherwise). Build and Build and Update Deployment pass `-Dprotobuf_local_dir=<dir> -Dprotobuf_dir=<dir>` (overrides build/ant.properties, never edits it) and prepend `<dir>` to PATH
- Credential resolution (`settings/CredentialResolver`): Settings value wins; if blank, fall back to global — CMTool → `~/.zide/zide.conf` (`zide.cmtools.authtoken`); Wget → `~/.wgetrc` → `~/.netrc`; Git Settings pre-fill New Project Username/Password (typed values used for clone/branch listing via GIT_ASKPASS; blank → `git credential fill` / `~/.netrc`); Zoho Repo → `~/.hgrc [auth]` → `~/.netrc`
- CMTool and Wget are mandatory: missing in both → action blocked with "Open Settings" dialog; startup balloon
- New Project shows Username/Password (pre-filled from Settings → Tools → Zide → Git). When both are filled, clone and branch listing use those via GIT_ASKPASS (with `credential.helper=` so nothing is stored). When blank, fall back to git credential helper / `~/.netrc`. Settings Wget creds via temp `WGETRC`
- Plugin never writes to the system credential store (no `git credential approve/reject`, no keychain writes)

## Keyboard Shortcuts

- Run: Ctrl+Shift+I
- Debug: Ctrl+Shift+D
- Stop: Ctrl+Shift+.
- Build: Ctrl+Shift+B
- Build and Update Deployment: Ctrl+Shift+Alt+B
- Update Deployment: Ctrl+Shift+U
- App Logs: Ctrl+Shift+L
- Clear App Logs: Option+Shift+K (Alt+Shift+K)

## Tool Window: SAS-ZIDE (bottom)

- Tabs: Servers (tree), Output (console), App Logs (console)
- Toolbar: Add, Refresh, Stop, Restart (Servers tab); Refresh, Clear App Logs (App Logs tab)

## Important Implementation Details

- TomcatManager implements Disposable (kills servers on IDE quit)
- serverProcesses uses ConcurrentHashMap for thread safety
- JPDA_ADDRESS format: `*:port` (JDK 9+ compatible)
- DebugOnServerAction sets module on RemoteConfiguration for breakpoint resolution
- AppLogsAction reads only last 5000 lines (tail-read via RandomAccessFile)
- ServerActionUtil uses Messages.showChooseDialog (modal, synchronous)
- ProcessUtil.executeStreaming delivers raw text chunks (don't append \n)
- ZideConfigParser uses mtime-based in-memory caching
- ~/.wgetrc checked on startup; missing → balloon warning
- PathResolver.resolveWebappDirectory: tries PARENT_SERVICE → docBase from server.xml → scans webapps/ for WEB-INF/classes/
- configureCompilerOutputForDeployment: sets IntelliJ module output to WEB-INF/classes/ via CompilerModuleExtension
- buildProjectAndWait: CompilerManager.make() with CountDownLatch (120s timeout)
- configureProjectLibraries: creates "ZIDE-WEB-INF-lib" project library from all WEB-INF/lib/*.jar
- DebuggerSettings.RUN_HOTSWAP_ALWAYS set for auto hot-swap without dialog
- Create order (Eclipse-aligned): pre hooks → module → post/zide hooks → props dialog → open + auto Tomcat register
- Config replace at start after syncServerXml; never download/replace sas.keystore

## Update Plugin Version Workflow

When the user says **update plugin version** (or equivalent: bump version, cut a release), perform all three steps:

### 1. Bump version in all sources
- `gradle.properties` — `pluginVersion`
- `zide-plugin.xml` — `version` attribute and download URL
- `CLAUDE.md` — Current Version line above

Default bump: patch (`0.0.N` → `0.0.N+1`) unless directed otherwise.

### 2. Update changelogs
- `CHANGELOG.md` — new `## [X.Y.Z] — YYYY-MM-DD` section
- `src/main/resources/META-INF/plugin.xml` — prepend `<b>X.Y.Z</b>` + `<ul>` block inside `<change-notes>`

Derive bullets from `git log` since the last version tag.

### 3. Draft GitHub release note (V{version} style)

```markdown
## ZIDE IntelliJ Plugin v{version}

IntelliJ IDEA plugin for Zoho ZIDE workflows — project create, Tomcat lifecycle, deploy sync, and debug.

**Requires:** IntelliJ IDEA 2024.3+ (Community or Ultimate)

### Highlights
- **Short headline** — one-line benefit

### What's new
#### Debug
- bullet…

### Install
1. Download `zide-intelliJ-plugin-{version}.zip` from this release
2. IntelliJ → **Settings → Plugins → ⚙️ → Install Plugin from Disk…**
3. Select the zip → restart the IDE
```

Do **not** create a git tag, GitHub release, or commit unless the user explicitly asks.

After the three steps, run `./gradlew clean buildPlugin` and report the zip path.

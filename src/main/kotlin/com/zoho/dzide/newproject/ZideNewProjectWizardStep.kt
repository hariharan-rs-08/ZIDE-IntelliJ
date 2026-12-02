package com.zoho.dzide.newproject

import com.intellij.ide.wizard.AbstractNewProjectWizardStep
import com.intellij.ide.wizard.NewProjectWizardBaseData
import com.intellij.ide.wizard.NewProjectWizardStep
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.observable.properties.GraphProperty
import com.intellij.openapi.observable.util.equalsTo
import com.intellij.openapi.observable.util.trim
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.ProjectJdkTable
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.dsl.builder.*
import com.zoho.dzide.settings.CredentialResolver
import com.zoho.dzide.settings.PasswordFieldWithToggle
import com.zoho.dzide.settings.ZideSettingsState
import com.zoho.dzide.vcs.GitService
import javax.swing.DefaultComboBoxModel
import javax.swing.SwingUtilities

class ZideNewProjectWizardStep(parentStep: NewProjectWizardStep) : AbstractNewProjectWizardStep(parentStep) {

    private val settings = ZideSettingsState.getInstance()
    private val jdkProperty: GraphProperty<String> = propertyGraph.property("")
    private val serviceProperty: GraphProperty<String> = propertyGraph.property("")
    private val myServicesOnlyProperty: GraphProperty<Boolean> = propertyGraph.property(false)
    private val branchProperty: GraphProperty<String> = propertyGraph.property("master")
    private val gitUsernameProperty: GraphProperty<String> = propertyGraph.property(settings.gitUsername)
    private val buildTypeProperty: GraphProperty<String> = propertyGraph.property("remote")
    private val buildUrlProperty: GraphProperty<String> = propertyGraph.property("")
    private val localBuildPathProperty: GraphProperty<String> = propertyGraph.property("")
    private val useProductUrlProperty: GraphProperty<Boolean> = propertyGraph.property(false)
    private val miDeploymentProperty: GraphProperty<Boolean> = propertyGraph.property(false)
    private val startAfterCreateProperty: GraphProperty<Boolean> = propertyGraph.property(false)
    private val runnableServicesProperty: GraphProperty<String> = propertyGraph.property("")
    private val gitPasswordField = PasswordFieldWithToggle().also {
        it.text = settings.getPassword(ZideSettingsState.KEY_GIT_PASSWORD)
    }

    private var products = listOf<CmToolApiClient.Product>()
    private val serviceModel = DefaultComboBoxModel<String>()
    private val jdkModel = DefaultComboBoxModel<String>()

    override fun setupUI(builder: Panel) {
        loadProducts()
        loadJdks()

        builder.apply {
            row("JDK:") {
                comboBox(jdkModel)
                    .bindItem(jdkProperty)
                    .align(AlignX.FILL)
            }

            row("Service:") {
                comboBox(serviceModel)
                    .bindItem(serviceProperty)
                    .columns(COLUMNS_MEDIUM)
                    .validationOnInput { combo ->
                        val selected = combo.selectedItem as? String ?: ""
                        if (selected.isBlank() || selected == "Loading..." || selected == "Connection failed") {
                            ValidationInfo("Service is required", combo)
                        } else null
                    }
                checkBox("My services only")
                    .bindSelected(myServicesOnlyProperty)
                    .onChanged { loadProducts() }
            }
            row("") {
                comment("Select the service for which you want to create the project")
            }

            separator()

            row("Branch:") {
                textField()
                    .bindText(branchProperty)
                    .columns(COLUMNS_MEDIUM)
                    .validationOnInput { field ->
                        if (field.text.trim().isEmpty()) {
                            ValidationInfo("Branch name cannot be empty", field)
                        } else null
                    }
                    .validationOnApply { field ->
                        validateBranch(field.text.trim(), field)
                    }
            }
            row("") {
                comment("Branch to clone from the repository (validated against remote)")
            }

            row("Username:") {
                textField()
                    .bindText(gitUsernameProperty)
                    .columns(COLUMNS_MEDIUM)
            }

            row("Password:") {
                cell(gitPasswordField)
                    .align(AlignX.FILL)
                    .resizableColumn()
            }
            row("") {
                comment("Repository credentials. Leave blank to use git credential helper / ~/.netrc")
            }

            separator()

            row("Build Type:") {
                segmentedButton(listOf("remote", "local")) { text = it.replaceFirstChar { c -> c.uppercase() } }
                    .bind(buildTypeProperty)
            }

            row {
                checkBox("Use product download URL")
                    .bindSelected(useProductUrlProperty)
                    .onChanged {
                        if (useProductUrlProperty.get()) {
                            val clean = serviceProperty.get().removePrefix("★ ").trim()
                            val product = products.find { it.name == clean }
                            if (!product?.downloadUrl.isNullOrBlank()) {
                                buildUrlProperty.set(product!!.downloadUrl)
                            }
                        }
                    }
            }.visibleIf(buildTypeProperty.equalsTo("remote"))

            row("Build URL:") {
                textField()
                    .bindText(buildUrlProperty)
                    .columns(COLUMNS_LARGE)
                    .validationOnInput { field ->
                        if (buildTypeProperty.get() == "remote" && field.text.isBlank()) {
                            ValidationInfo("Build URL is required for remote builds", field)
                        } else null
                    }
            }.visibleIf(buildTypeProperty.equalsTo("remote"))

            row("Build File:") {
                textFieldWithBrowseButton(
                    FileChooserDescriptorFactory.createSingleFileDescriptor("zip").withTitle("Select Build Zip"),
                    context.project
                )
                    .bindText(localBuildPathProperty)
                    .columns(COLUMNS_LARGE)
                    .validationOnInput { field ->
                        if (buildTypeProperty.get() == "local" && field.text.isBlank()) {
                            ValidationInfo("Build file is required for local builds", field)
                        } else null
                    }
            }.visibleIf(buildTypeProperty.equalsTo("local"))

            row {
                checkBox("MI deployment")
                    .bindSelected(miDeploymentProperty)
                checkBox("Start server after create (debug)")
                    .bindSelected(startAfterCreateProperty)
            }

            row("Runnable services:") {
                textField()
                    .bindText(runnableServicesProperty)
                    .columns(COLUMNS_MEDIUM)
                comment("Comma-separated service keys (optional)")
            }


        }
    }

    override fun setupProject(project: Project) {
        val baseData = data.getUserData(NewProjectWizardBaseData.KEY) ?: return
        val projectName = baseData.name
        val projectPath = baseData.path

        if (!ZideProjectCreator.ensureMandatoryCredentials(project)) return

        val cleanServiceName = serviceProperty.get().removePrefix("★ ").trim()
        val selectedProduct = products.find { it.name == cleanServiceName }

        saveRecentService(cleanServiceName)
        val selectedJdkHome = resolveJdkHomePath(jdkProperty.get())
        val selectedJdkName = resolveJdkName(jdkProperty.get())

        val wizardResult = ZideProjectWizardDialog.WizardResult(
            name = projectName,
            location = projectPath,
            jdk = jdkProperty.get(),
            jdkHomePath = selectedJdkHome,
            jdkName = selectedJdkName,
            branch = branchProperty.get(),
            buildType = buildTypeProperty.get(),
            buildUrl = if (useProductUrlProperty.get() && buildUrlProperty.get().isBlank()) {
                selectedProduct?.downloadUrl ?: ""
            } else buildUrlProperty.get(),
            localBuildPath = localBuildPathProperty.get(),
            repositoryUrl = selectedProduct?.repositoryUrl ?: "",
            serviceName = selectedProduct?.name ?: "",
            downloadUrl = selectedProduct?.downloadUrl ?: "",
            miDeployment = miDeploymentProperty.get(),
            startAfterCreate = startAfterCreateProperty.get(),
            runnableServices = runnableServicesProperty.get().trim(),
            gitUsername = gitUsernameProperty.get().trim(),
            gitPassword = gitPasswordField.text
        )

        val creator = ZideProjectCreator(wizardResult)

        // Modal dialog so clone/download progress is visible; pass existing project to avoid
        // delete + openOrImport race with the wizard-created project.
        ProgressManager.getInstance().run(object : Task.Modal(project, "Creating ZIDE Project: $projectName", true) {
            override fun run(indicator: ProgressIndicator) {
                creator.create(indicator, existingProject = project)
            }
        })
    }

    private fun validateBranch(branchText: String, component: javax.swing.JTextField): ValidationInfo? {
        if (branchText.isBlank()) {
            return ValidationInfo("Branch name cannot be empty", component)
        }
        val cleanServiceName = serviceProperty.get().removePrefix("★ ").trim()
        val selectedProduct = products.find { it.name == cleanServiceName }
        val repoUrl = selectedProduct?.repositoryUrl
        if (repoUrl.isNullOrBlank()) return null

        val username = gitUsernameProperty.get().trim()
        val password = gitPasswordField.text
        val credential = if (username.isNotEmpty() && password.isNotEmpty()) {
            username to password
        } else {
            null
        }

        return try {
            if (!GitService.branchExists(repoUrl, branchText, credential)) {
                ValidationInfo("Branch '$branchText' not found in repository", component)
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private fun loadProducts() {
        val token = CredentialResolver.resolveCmToolToken()?.secret.orEmpty()
        if (token.isBlank()) {
            serviceModel.removeAllElements()
            serviceModel.addElement("CMTool token not configured")
            return
        }

        val personalOnly = myServicesOnlyProperty.get()
        serviceModel.removeAllElements()
        serviceModel.addElement("Loading...")

        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val fetched = CmToolApiClient.fetchProducts(token, personalOnly)
                val recentNames = getRecentServiceNames()

                val recentProducts = fetched.filter { it.name in recentNames }
                    .sortedBy { recentNames.indexOf(it.name) }
                val otherProducts = fetched.filterNot { it.name in recentNames }
                    .sortedBy { it.name }

                SwingUtilities.invokeLater {
                    products = fetched
                    serviceModel.removeAllElements()
                    if (recentProducts.isNotEmpty()) {
                        for (product in recentProducts) {
                            serviceModel.addElement("★ ${product.name}")
                        }
                    }
                    for (product in otherProducts) {
                        serviceModel.addElement(product.name)
                    }
                }
            } catch (_: Exception) {
                SwingUtilities.invokeLater {
                    serviceModel.removeAllElements()
                    serviceModel.addElement("Connection failed")
                }
            }
        }
    }

    private fun loadJdks() {
        jdkModel.removeAllElements()
        val jdks = ProjectJdkTable.getInstance().allJdks
        for (jdk in jdks) {
            jdkModel.addElement("${jdk.name} (${jdk.homePath ?: "unknown"})")
        }

        if (jdkModel.size == 0) {
            val javaHome = System.getenv("JAVA_HOME") ?: System.getProperty("java.home")
            if (!javaHome.isNullOrBlank()) {
                jdkModel.addElement("System JDK ($javaHome)")
            }
        }

        if (jdkModel.size == 0) {
            jdkModel.addElement("No JDK configured")
        }
    }

    private fun resolveJdkHomePath(comboText: String): String {
        val jdks = ProjectJdkTable.getInstance().allJdks
        for (jdk in jdks) {
            val display = "${jdk.name} (${jdk.homePath ?: "unknown"})"
            if (display == comboText) return jdk.homePath ?: ""
        }
        return ""
    }

    private fun resolveJdkName(comboText: String): String {
        val jdks = ProjectJdkTable.getInstance().allJdks
        for (jdk in jdks) {
            val display = "${jdk.name} (${jdk.homePath ?: "unknown"})"
            if (display == comboText) return jdk.name
        }
        return ""
    }

    companion object {
        private const val RECENT_SERVICES_KEY = "dzide.recent.services"
        private const val MAX_RECENT = 5

        private fun getRecentServiceNames(): List<String> {
            val stored = PropertiesComponent.getInstance().getValue(RECENT_SERVICES_KEY, "")
            return if (stored.isNotEmpty()) stored.split(",") else emptyList()
        }

        private fun saveRecentService(serviceName: String) {
            if (serviceName.isBlank()) return
            val recent = getRecentServiceNames().toMutableList()
            recent.remove(serviceName)
            recent.add(0, serviceName)
            val trimmed = recent.take(MAX_RECENT)
            PropertiesComponent.getInstance().setValue(RECENT_SERVICES_KEY, trimmed.joinToString(","))
        }
    }
}

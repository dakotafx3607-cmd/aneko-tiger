package org.nqmgaming.aneko.presentation

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Xml
import android.widget.Toast
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.preference.PreferenceManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.nqmgaming.aneko.R
import org.nqmgaming.aneko.core.data.ApiService
import org.nqmgaming.aneko.core.data.entity.SkinEntity
import org.nqmgaming.aneko.core.data.repository.SkinRepository
import org.nqmgaming.aneko.core.networking.ApiResult
import org.nqmgaming.aneko.core.pet.CodexPetContract
import org.nqmgaming.aneko.core.pet.CodexPetPackage
import org.nqmgaming.aneko.core.pet.CodexPetSource
import org.nqmgaming.aneko.core.service.AnimationService
import org.nqmgaming.aneko.core.service.PetSlots
import org.nqmgaming.aneko.core.util.SafeZipExtractor
import org.nqmgaming.aneko.data.SkinCollection
import org.xmlpull.v1.XmlPullParser
import timber.log.Timber
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class AnekoViewModel @Inject constructor(
    application: Application,
    private val repo: SkinRepository,
    private val apiService: ApiService
) : AndroidViewModel(application) {
    companion object {
        const val PREF_KEY_THEME = "theme"
        const val PREF_KEY_ACCENT = "accent_color"
        const val PREF_KEY_DYNAMIC_COLOR = "dynamic_color"
        const val PREF_KEY_FINISHED_SETUP = "finished_setup"
        const val PREF_KEY_KNOWN_SKINS = "known_skins"
        const val BUILTIN_SKIN_PACKAGE = "org.nqmgaming.aneko"
        const val PREF_KEY_CUSTOM_SKINS = "tiger.custom_skins"
    }

    private val _uiState = MutableStateFlow(ANekoState())
    val uiState = _uiState.asStateFlow()

    private val prefs: SharedPreferences =
        PreferenceManager.getDefaultSharedPreferences(application)
    private val _isEnabledState =
        MutableStateFlow(prefs.getBoolean(AnimationService.PREF_KEY_ENABLE, false))
    val isEnabledState: StateFlow<Boolean> = _isEnabledState.asStateFlow()

    private val _isFinishedSetup =
        MutableStateFlow(prefs.getBoolean(PREF_KEY_FINISHED_SETUP, false))
    val isFinishedSetup: StateFlow<Boolean> = _isFinishedSetup.asStateFlow()
    // Tiger patch: package names of pets the user imported themselves ("custom pets").
    private val _customSkins = MutableStateFlow(
        prefs.getStringSet(PREF_KEY_CUSTOM_SKINS, emptySet())?.toSet() ?: emptySet()
    )
    val customSkins: StateFlow<Set<String>> = _customSkins.asStateFlow()

    private fun setCustomSkin(packageName: String, isCustom: Boolean) {
        val updated = (prefs.getStringSet(PREF_KEY_CUSTOM_SKINS, emptySet()) ?: emptySet())
            .toMutableSet()
            .apply { if (isCustom) add(packageName) else remove(packageName) }
        prefs.edit { putStringSet(PREF_KEY_CUSTOM_SKINS, updated) }
    }

    private val preferenceChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { sharedPreferences, key ->
            when (key) {
                PREF_KEY_CUSTOM_SKINS -> {
                    _customSkins.value =
                        sharedPreferences.getStringSet(key, emptySet())?.toSet() ?: emptySet()
                }

                AnimationService.PREF_KEY_ENABLE -> {
                    _isEnabledState.value = sharedPreferences.getBoolean(key, false)
                }

                PREF_KEY_THEME -> {
                    _isDarkTheme.value = sharedPreferences.getString(key, "light") == "dark"
                }

                PREF_KEY_ACCENT -> {
                    _accentColor.value =
                        org.nqmgaming.aneko.presentation.ui.theme.AccentColor.fromKey(
                            sharedPreferences.getString(key, "coral") ?: "coral"
                        )
                }

                PREF_KEY_DYNAMIC_COLOR -> {
                    _isDynamicColor.value = sharedPreferences.getBoolean(key, false)
                }
            }
        }

    init {
        prefs.registerOnSharedPreferenceChangeListener(preferenceChangeListener)
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val skinsRoot = File(getApplication<Application>().filesDir, "skins")
                skinsRoot.listFiles()
                    ?.asSequence()
                    ?.filter { it.isDirectory && it.name.startsWith("codex.") }
                    ?.map { File(it, "pet.json") }
                    ?.filter { it.isFile }
                    ?.forEach { manifestFile ->
                        runCatching {
                            CodexPetPackage.repairPreviewIfNeeded(manifestFile)
                        }.onFailure { error ->
                            Timber.w(error, "Could not repair Codex pet preview: %s", manifestFile)
                        }
                    }
            }
            repo.observeSkins()
                .collect { skins ->
                    _uiState.update { it.copy(skins = skins) }
                }
        }
        getSkinCollection()
    }

    override fun onCleared() {
        super.onCleared()
        prefs.unregisterOnSharedPreferenceChangeListener(preferenceChangeListener)
    }

    private val _isDarkTheme =
        MutableStateFlow(prefs.getString(PREF_KEY_THEME, "light") == "dark")
    val isDarkTheme: StateFlow<Boolean> = _isDarkTheme.asStateFlow()

    private val _accentColor = MutableStateFlow(
        org.nqmgaming.aneko.presentation.ui.theme.AccentColor.fromKey(
            prefs.getString(PREF_KEY_ACCENT, "coral") ?: "coral"
        )
    )
    val accentColor: StateFlow<org.nqmgaming.aneko.presentation.ui.theme.AccentColor> =
        _accentColor.asStateFlow()

    private val _isDynamicColor =
        MutableStateFlow(prefs.getBoolean(PREF_KEY_DYNAMIC_COLOR, false))
    val isDynamicColor: StateFlow<Boolean> = _isDynamicColor.asStateFlow()

    private val _isFirstLaunch =
        MutableStateFlow(prefs.getBoolean("is_first_launch_share_skin_fix_ar", true))
    val isFirstLaunch: StateFlow<Boolean> = _isFirstLaunch.asStateFlow()

    fun setFirstLaunchDone() {
        prefs.edit {
            putBoolean("is_first_launch_share_skin_fix_ar", false)
        }
        _isFirstLaunch.value = false
    }

    fun toggleTheme() {
        val newTheme = if (_isDarkTheme.value) "light" else "dark"
        prefs.edit { putString(PREF_KEY_THEME, newTheme) }
    }

    fun setAccentColor(accent: org.nqmgaming.aneko.presentation.ui.theme.AccentColor) {
        prefs.edit {
            putString(PREF_KEY_ACCENT, accent.key)
            putBoolean(PREF_KEY_DYNAMIC_COLOR, false)
        }
    }

    fun toggleDynamicColor() {
        prefs.edit { putBoolean(PREF_KEY_DYNAMIC_COLOR, !_isDynamicColor.value) }
    }

    fun updateAnimationEnabled(enabled: Boolean) {
        // if empty, use default skin
        if (prefs.getString(AnimationService.PREF_KEY_SKIN_COMPONENT, "org.nqmgaming.aneko")
                .isNullOrBlank()
        ) {
            val defaultSkin = _uiState.value.skins.firstOrNull { it.isBuiltin }
            defaultSkin?.let {
                prefs.edit {
                    putString(AnimationService.PREF_KEY_SKIN_COMPONENT, it.packageName)
                }
            }
        }
        prefs.edit { putBoolean(AnimationService.PREF_KEY_ENABLE, enabled) }
    }

    fun onToggleSkin(packageName: String, context: Context) {
        viewModelScope.launch {
            val currentActive = repo.countActive()
            val skin = _uiState.value.skins.find { it.packageName == packageName }
            val isCurrentlyActive = skin?.isActive == true

            // Tiger patch: no more 6-pet limit.

            // If trying to deselect the last one, ignore (must have at least 1)
            if (isCurrentlyActive && currentActive <= 1) return@launch

            repo.toggleActive(packageName)

            // After toggling, sync prefs with active skins
            // Small delay to let Flow update
            delay(100)
            val activeSkins =
                _uiState.value.skins.filter { it.isActive || (it.packageName == packageName && !isCurrentlyActive) }
                    .filterNot { it.packageName == packageName && isCurrentlyActive }

            prefs.edit {
                putString(AnimationService.PREF_KEY_NEKO_COUNT, activeSkins.size.toString())
                // Set the first active skin as primary
                if (activeSkins.isNotEmpty()) {
                    putString(
                        AnimationService.PREF_KEY_SKIN_COMPONENT,
                        activeSkins.first().packageName
                    )
                }
                // Map each active skin to a slot and clean up the rest (no cap)
                PetSlots.write(this, prefs, activeSkins.map { it.packageName })
            }
        }
    }

    fun onDeselectSkin(skin: SkinEntity, context: Context) {
        if (skin.isBuiltin) {
            Toast.makeText(
                context,
                "Cannot remove built-in skin: ${skin.name}",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        viewModelScope.launch {
            // 1. Remove skin files from storage
            val skinsRoot = File(context.filesDir, "skins").apply { mkdirs() }
            val destDir = File(skinsRoot, skin.packageName)
            if (destDir.exists()) {
                destDir.deleteRecursively()
            }

            // 2. Remove skin from database
            repo.removeSkin(skin)
            setCustomSkin(skin.packageName, false)

            // 3. Small delay to let Flow update the skins list
            delay(100)

            // 4. Rebuild slot prefs from remaining active skins
            val remainingActive = _uiState.value.skins
                .filter { it.isActive && it.packageName != skin.packageName }

            prefs.edit {
                if (remainingActive.isNotEmpty()) {
                    // Set first remaining active skin as primary
                    putString(
                        AnimationService.PREF_KEY_SKIN_COMPONENT,
                        remainingActive.first().packageName
                    )
                    // Reassign slots to consecutive indices and clean up leftovers
                    PetSlots.write(this, prefs, remainingActive.map { it.packageName })
                    // Update neko count → triggers AnimationService restart
                    putString(
                        AnimationService.PREF_KEY_NEKO_COUNT,
                        remainingActive.size.toString()
                    )
                } else {
                    // No active skins left → clear everything and stop the service
                    remove(AnimationService.PREF_KEY_SKIN_COMPONENT)
                    PetSlots.clearFrom(this, prefs, 0)
                    putString(AnimationService.PREF_KEY_NEKO_COUNT, "0")
                    putBoolean(AnimationService.PREF_KEY_ENABLE, false)
                }
            }
        }
    }

    fun disableAnimation() {
        prefs.edit {
            putBoolean(
                AnimationService.PREF_KEY_VISIBLE,
                false
            )
        }
    }

    fun enableAnimation() {
        prefs.edit {
            putBoolean(
                AnimationService.PREF_KEY_VISIBLE,
                true
            )
        }
    }

    fun updateNotificationPermission(granted: Boolean) {
        prefs.edit {
            putBoolean(
                AnimationService.PREF_KEY_NOTIFICATION_ENABLE,
                granted
            )
        }
    }

    /**
     * Tiger patch: imports a pet picked by the user as a *custom pet*.
     * It never replaces a pet that is already installed: if the same pet (or another pet with
     * the same id) exists, it is installed as a new copy ("Name (2)", "Name (3)", ...), so you can
     * keep as many custom pets as you like, including several of the same one.
     */
    suspend fun importCustomPet(context: Context, uri: Uri): String? {
        val pkg = importSkinFromUri(context, uri, asNewCopy = true) ?: return null
        setCustomSkin(pkg, true)
        return pkg
    }

    private suspend fun uniqueCodexSource(source: CodexPetSource): CodexPetSource {
        if (repo.findByPackageName(source.packageName) == null) return source
        val baseId = CodexPetContract.sanitizeId(source.manifest.id).take(70)
        var n = 2
        while (repo.findByPackageName(CodexPetContract.packageName("$baseId-$n")) != null) n++
        return source.copy(
            manifest = source.manifest.copy(
                id = "$baseId-$n",
                displayName = "${source.manifest.displayName} ($n)",
            )
        )
    }

    private suspend fun uniqueClassicPackage(packageName: String): Pair<String, Int> {
        var n = 2
        while (repo.findByPackageName("$packageName.copy$n") != null) n++
        return "$packageName.copy$n" to n
    }

    suspend fun importSkinFromUri(
        context: Context,
        uri: Uri,
        overwrite: Boolean = true,
        codexPetIdOverride: String? = null,
        authorOverride: String? = null,
        versionOverride: String? = null,
        asNewCopy: Boolean = false,
    ): String? = withContext(Dispatchers.IO) {
        val tempDir = File(context.cacheDir, "skin_import_${UUID.randomUUID()}").apply { mkdirs() }
        val displayName = queryDisplayName(context, uri) ?: uri.lastPathSegment ?: "Codex Pet"
        val mimeType = context.contentResolver.getType(uri).orEmpty()
        val isAtlas = mimeType == "image/png" || mimeType == "image/webp" ||
            displayName.endsWith(".png", ignoreCase = true) ||
            displayName.endsWith(".webp", ignoreCase = true)

        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                if (isAtlas) {
                    val extension = if (displayName.endsWith(".png", true)) "png" else "webp"
                    val atlasFile = File(tempDir, "spritesheet.$extension")
                    copyWithLimit(input, atlasFile, CodexPetContract.MAX_ATLAS_BYTES)
                    val parsedSource = CodexPetPackage.fromStandalone(atlasFile, displayName)
                    val namedSource = if (codexPetIdOverride.isNullOrBlank()) {
                        parsedSource
                    } else {
                        parsedSource.copy(
                            manifest = parsedSource.manifest.copy(id = codexPetIdOverride)
                        )
                    }
                    val source = if (asNewCopy) uniqueCodexSource(namedSource) else namedSource
                    val existing = repo.findByPackageName(source.packageName)
                    val skin = CodexPetPackage.install(
                        source = source,
                        skinsRoot = File(context.filesDir, "skins"),
                        overwrite = overwrite || asNewCopy,
                        isBuiltin = existing?.isBuiltin ?: false,
                        isActive = existing?.isActive ?: false,
                        author = authorOverride,
                        catalogVersion = versionOverride,
                    )
                    repo.upsertSkin(skin)
                    skin.packageName
                } else {
                    importSkinFromStream(
                        context = context,
                        inputStream = input,
                        tempDir = tempDir,
                        overwrite = overwrite,
                        codexPetIdOverride = codexPetIdOverride,
                        authorOverride = authorOverride,
                        versionOverride = versionOverride,
                        asNewCopy = asNewCopy,
                    )
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "Failed to import skin from %s", uri)
            null
        } finally {
            tempDir.deleteRecursively()
        }
    }

    suspend fun importSkinFromAssets(
        context: Context,
        folderName: String,
        overwrite: Boolean = true,
        isBuiltin: Boolean? = null,
        isActive: Boolean? = null,
    ): String? {
        val tempDir = File(context.cacheDir, "skin_temp_assets_$folderName").apply {
            deleteRecursively()
            mkdirs()
        }

        return try {
            val assetManager = context.assets
            val assetFiles = assetManager.list(folderName) ?: arrayOf()
            for (fileName in assetFiles) {
                if (fileName.equals(
                        "__MACOSX",
                        ignoreCase = true
                    ) || fileName.endsWith(".DS_Store")
                ) {
                    continue
                }
                val assetPath = "$folderName/$fileName"
                // Check if the asset exists before opening
                if (assetManager.list(folderName)?.contains(fileName) == true) {
                    val outFile = File(tempDir, fileName)
                    assetManager.open(assetPath).use { input ->
                        BufferedOutputStream(FileOutputStream(outFile)).use { bos ->
                            input.copyTo(bos)
                        }
                    }
                } else {
                    // Log missing asset for debugging
                    Timber.e("Asset not found: $assetPath")
                }
            }
            importSkinFromStream(
                context = context,
                inputStream = null,
                tempDir = tempDir,
                overwrite = overwrite,
                isBuiltin = isBuiltin,
                isActive = isActive,
            )
        } catch (e: Exception) {
            e.printStackTrace()
            tempDir.deleteRecursively()
            null
        }
    }

    suspend fun importSkinFromStream(
        context: Context,
        inputStream: InputStream?,
        tempDir: File,
        overwrite: Boolean,
        isBuiltin: Boolean? = null,
        isActive: Boolean? = null,
        codexPetIdOverride: String? = null,
        authorOverride: String? = null,
        versionOverride: String? = null,
        asNewCopy: Boolean = false,
    ): String? = withContext(Dispatchers.IO) {
        try {
            if (tempDir.listFiles().isNullOrEmpty()) {
                if (inputStream == null) return@withContext null
                unzipToTempDir(inputStream, tempDir)
            }

            val manifestFile = CodexPetPackage.findManifest(tempDir)
            if (manifestFile != null) {
                val parsedSource = CodexPetPackage.fromManifest(manifestFile)
                val namedSource = if (codexPetIdOverride.isNullOrBlank()) {
                    parsedSource
                } else {
                    parsedSource.copy(
                        manifest = parsedSource.manifest.copy(id = codexPetIdOverride)
                    )
                }
                val source = if (asNewCopy) uniqueCodexSource(namedSource) else namedSource
                val existing = repo.findByPackageName(source.packageName)
                val skin = CodexPetPackage.install(
                    source = source,
                    skinsRoot = File(context.filesDir, "skins"),
                    overwrite = overwrite || asNewCopy,
                    isBuiltin = isBuiltin ?: existing?.isBuiltin ?: false,
                    isActive = isActive ?: existing?.isActive ?: false,
                    author = authorOverride,
                    catalogVersion = versionOverride,
                )
                repo.upsertSkin(skin)
                return@withContext skin.packageName
            }

            val skinXmlFile = tempDir.walkTopDown()
                .maxDepth(4)
                .firstOrNull { it.isFile && it.name.equals("skin.xml", ignoreCase = true) }
                ?: return@withContext null
            val parsedSkin = parseSkinMetadata(skinXmlFile, context)
            val existing = parsedSkin?.let { repo.findByPackageName(it.packageName) }
            var skin = parsedSkin?.copy(
                isBuiltin = isBuiltin ?: existing?.isBuiltin ?: parsedSkin.isBuiltin,
                isActive = isActive ?: existing?.isActive ?: parsedSkin.isActive,
            )
            if (skin == null || skin.packageName.isBlank()) {
                return@withContext null
            }
            // Tiger patch: a custom pet never overwrites an installed one; it becomes a copy.
            if (asNewCopy && existing != null) {
                val oldPackage = skin.packageName
                val (newPackage, n) = uniqueClassicPackage(oldPackage)
                skin = skin.copy(
                    packageName = newPackage,
                    name = "${skin.name} ($n)",
                    isBuiltin = false,
                    isActive = false,
                )
                runCatching {
                    skinXmlFile.writeText(
                        skinXmlFile.readText().replace(
                            "package=\"$oldPackage\"",
                            "package=\"$newPackage\""
                        )
                    )
                }
            }

            val validationResult = validateSkinImages(skinXmlFile, skinXmlFile.parentFile!!)
            if (validationResult.any { it.startsWith("Missing images") }) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        context,
                        "Skin validation failed: ${validationResult.joinToString(", ")}",
                        Toast.LENGTH_LONG
                    ).show()
                }
                return@withContext null
            }

            val destDir = File(File(context.filesDir, "skins"), skin.packageName).apply { mkdirs() }
            moveSkinFilesToFinalDestination(skinXmlFile.parentFile!!, destDir, overwrite)

            repo.upsertSkin(skin)
            return@withContext skin.packageName

        } catch (e: Exception) {
            Timber.e(e, "Failed to import skin")
            return@withContext null
        } finally {
            tempDir.deleteRecursively()
        }
    }


    fun parseSkinMetadata(xmlFile: File, context: Context): SkinEntity? {
        var pkg: String
        var author: String
        var name: String
        var preview: String
        var version: String

        FileInputStream(xmlFile).use { input ->
            val parser = Xml.newPullParser()
            parser.setInput(input, null)
            var event = parser.eventType

            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name.equals(
                        "motion-params",
                        ignoreCase = true
                    )
                ) {
                    pkg = parser.getAttributeValue(null, "package")
                    if (pkg.isBlank()) {
                        return null
                    }
                    author = parser.getAttributeValue(null, "author")
                    if (author.isBlank()) {
                        return null
                    }
                    name = parser.getAttributeValue(null, "name")
                    if (name.isBlank()) {
                        return null
                    }
                    preview = parser.getAttributeValue(null, "preview")
                    if (preview.isBlank()) {
                        return null
                    }
                    version = parser.getAttributeValue(null, "version") ?: ""
                    return SkinEntity(
                        packageName = pkg,
                        author = author,
                        name = name,
                        previewPath = preview,
                        isActive = BUILTIN_SKIN_PACKAGE == pkg,
                        isFavorite = false,
                        isBuiltin = BUILTIN_SKIN_PACKAGE == pkg,
                        version = version,
                    )
                }
                event = parser.next()
            }
        }
        return null
    }


    fun unzipToTempDir(input: InputStream, tempDir: File): List<File> {
        return SafeZipExtractor.extract(input, tempDir)
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (column >= 0) cursor.getString(column) else null
        }
    }

    private fun copyWithLimit(input: InputStream, output: File, maxBytes: Long) {
        output.parentFile?.mkdirs()
        output.outputStream().buffered().use { stream ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= maxBytes) { "Codex spritesheet exceeds 20 MiB" }
                stream.write(buffer, 0, count)
            }
        }
    }

    fun moveSkinFilesToFinalDestination(sourceDir: File, destDir: File, overwrite: Boolean) {
        sourceDir.walkTopDown().forEach { file ->
            if (file.isFile) {
                val relativePath = file.relativeTo(sourceDir).path
                val destFile = File(destDir, relativePath)
                destFile.parentFile?.mkdirs()
                if (overwrite || !destFile.exists()) {
                    file.copyTo(destFile, overwrite = true)
                }
            }
        }
    }


    fun validateSkinImages(skinXmlFile: File, skinDir: File): List<String> {
        // Helper to collect drawables recursively
        fun collectDrawables(parser: XmlPullParser): Set<String> {
            val drawables = mutableSetOf<String>()
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    when (parser.name) {
                        "item" -> {
                            parser.getAttributeValue(null, "drawable")?.trim()
                                ?.let { drawables.add(it) }
                        }

                        "repeat-item" -> {
                            val depth = parser.depth
                            while (parser.next() != XmlPullParser.END_DOCUMENT &&
                                !(parser.eventType == XmlPullParser.END_TAG && parser.depth == depth && parser.name == "repeat-item")
                            ) {
                                if (parser.eventType == XmlPullParser.START_TAG && parser.name == "item") {
                                    parser.getAttributeValue(null, "drawable")?.trim()
                                        ?.let { drawables.add(it) }
                                }
                            }
                        }
                    }
                }
                event = parser.next()
            }
            return drawables
        }

        // 1. Parse skin.xml for all drawable names
        val drawables = FileInputStream(skinXmlFile).use { input ->
            val parser = Xml.newPullParser()
            parser.setInput(input, null)
            collectDrawables(parser)
        }

        // 2. List image files in skinDir
        val imageFiles = skinDir.listFiles { file ->
            file.isFile && (file.extension in listOf("png", "jpg", "jpeg", "webp"))
        }?.map { it.nameWithoutExtension }?.toSet() ?: emptySet()

        // 3. Find missing and extra images
        val missingImages = drawables.filter { it !in imageFiles }
        val extraImages = imageFiles.filter { it !in drawables }

        // 4. Return result
        return buildList {
            if (missingImages.isNotEmpty()) add("Missing images: $missingImages")
            if (extraImages.isNotEmpty()) add("Extra images: $extraImages")
            if (isEmpty()) add("All images match drawables.")
        }
    }

    fun getSkinCollection(isRefresh: Boolean = false) {
        viewModelScope.launch {
            apiService.getSkinCollection().collect { result ->
                when (result) {
                    is ApiResult.Error -> {
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                skinCollections = emptyList(),
                                isRefreshing = false
                            )
                        }
                    }

                    is ApiResult.Loading -> {
                        _uiState.update {
                            it.copy(
                                isLoading = !isRefresh,
                                isRefreshing = isRefresh,
                            )
                        }
                    }

                    is ApiResult.Success -> {
                        val fetchedCollections = result.data ?: emptyList()
                        val knownSkins = prefs.getStringSet(PREF_KEY_KNOWN_SKINS, emptySet()) ?: emptySet()
                        
                        var newSkins: List<SkinCollection> = emptyList()
                        if (!_isFirstLaunch.value) {
                            newSkins = fetchedCollections.filter { 
                                !it.isBuiltIn && !knownSkins.contains(it.packageName) 
                            }
                        }

                        _uiState.update {
                            it.copy(
                                skinCollections = fetchedCollections,
                                isLoading = false,
                                isRefreshing = false,
                                newAvailableSkins = newSkins
                            )
                        }

                    }
                }
            }
        }
    }

    fun getPetdexCollection(isRefresh: Boolean = false) {
        viewModelScope.launch {
            apiService.getPetdexCollection().collect { result ->
                when (result) {
                    is ApiResult.Error -> {
                        _uiState.update {
                            it.copy(
                                isPetdexLoading = false,
                                isPetdexRefreshing = false,
                                petdexCollections = it.petdexCollections ?: emptyList(),
                            )
                        }
                    }

                    is ApiResult.Loading -> {
                        _uiState.update {
                            it.copy(
                                isPetdexLoading = !isRefresh,
                                isPetdexRefreshing = isRefresh,
                            )
                        }
                    }

                    is ApiResult.Success -> {
                        _uiState.update {
                            it.copy(
                                petdexCollections = result.data ?: emptyList(),
                                isPetdexLoading = false,
                                isPetdexRefreshing = false,
                            )
                        }
                    }
                }
            }
        }
    }

    fun finishedSetup() {
        prefs.edit {
            putBoolean(PREF_KEY_FINISHED_SETUP, true)
        }
    }

    fun dismissNewSkinDialog() {
        val currentSkins = _uiState.value.newAvailableSkins
        if (currentSkins.isNotEmpty()) {
            val knownSkins = prefs.getStringSet(PREF_KEY_KNOWN_SKINS, emptySet()) ?: emptySet()
            val updatedKnownSkins = knownSkins.toMutableSet().apply {
                addAll(currentSkins.map { it.packageName })
            }
            prefs.edit { putStringSet(PREF_KEY_KNOWN_SKINS, updatedKnownSkins) }
        }

        _uiState.update {
            it.copy(newAvailableSkins = emptyList())
        }
    }
}

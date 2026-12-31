package com.screenshottranslator.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private sealed class IncomingImageState {
    data class Ready(val file: File) : IncomingImageState()
    data class Failed(val message: String) : IncomingImageState()
}

class MainActivity : ComponentActivity() {

    private lateinit var prefs: LanguagePrefs
    private lateinit var processor: OcrAndTranslator
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val incomingState = mutableStateOf<IncomingImageState?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ErrorReporter.installCrashHandler(applicationContext)
        prefs = LanguagePrefs(applicationContext)
        processor = OcrAndTranslator(applicationContext)
        handleIncomingIntent(intent)

        setContent {
            MaterialTheme {
                TranslatorScreen(
                    prefs = prefs,
                    processor = processor,
                    incomingState = incomingState.value,
                    onConsumeIncoming = { incomingState.value = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action ?: return
        val type = intent.type ?: ""

        val targetUri: Uri? = when (action) {
            Intent.ACTION_SEND -> {
                val streamUri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                val clipUri = intent.clipData?.let { if (it.itemCount > 0) it.getItemAt(0).uri else null }
                streamUri ?: clipUri ?: intent.data
            }
            Intent.ACTION_VIEW -> {
                val clipUri = intent.clipData?.let { if (it.itemCount > 0) it.getItemAt(0).uri else null }
                intent.data ?: clipUri
            }
            else -> null
        }

        if (targetUri == null) return
        if (type.isNotEmpty() && !type.startsWith("image/") && type != "*/*") return

        ioScope.launch {
            try {
                val cached = processor.cacheUri(targetUri)
                withContext(Dispatchers.Main) {
                    incomingState.value = IncomingImageState.Ready(cached)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val code = ErrorReporter.recordError(
                    applicationContext,
                    "INTENT-OPEN",
                    e,
                    "action=$action type=$type"
                )
                val detail = e.message ?: getString(R.string.err_open_image)
                withContext(Dispatchers.Main) {
                    incomingState.value = IncomingImageState.Failed("[$code] $detail")
                }
            }
        }
    }

    override fun onDestroy() {
        ioScope.cancel()
        processor.close()
        super.onDestroy()
    }
}

private enum class ViewMode { TRANSLATED, ORIGINAL, TEXT }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TranslatorScreen(
    prefs: LanguagePrefs,
    processor: OcrAndTranslator,
    incomingState: IncomingImageState?,
    onConsumeIncoming: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    val saved by prefs.savedLanguages.collectAsState(initial = null)
    val languages = remember { prefs.getAllLanguages() }

    var selectedSource by remember { mutableStateOf<String?>(null) }
    var selectedTarget by remember { mutableStateOf<String?>(null) }
    var needsRetranslate by remember { mutableStateOf(false) }

    LaunchedEffect(saved) {
        saved?.let { cfg ->
            if (selectedSource == null) selectedSource = cfg.sourceCode
            if (selectedTarget == null) selectedTarget = cfg.targetCode
        }
    }

    val readyText = stringResource(R.string.status_ready)
    var statusText by remember { mutableStateOf(readyText) }
    var busy by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val isWorking = busy || saving

    var cachedFile by remember { mutableStateOf<File?>(null) }
    var savedOutputUri by remember { mutableStateOf<Uri?>(null) }
    var pendingSaveBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var rotationDegrees by remember { mutableStateOf(0f) }
    var enhancedPhotoOcr by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(false) }

    var translatedBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var originalBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var translatedBlocks by remember { mutableStateOf<List<TranslatedBlock>>(emptyList()) }
    var viewMode by remember { mutableStateOf(ViewMode.TRANSLATED) }

    var zoom by remember { mutableStateOf(1f) }
    var offsetX by remember { mutableStateOf(0f) }
    var offsetY by remember { mutableStateOf(0f) }

    fun resetZoom() {
        zoom = 1f
        offsetX = 0f
        offsetY = 0f
    }

    fun persistBitmapToGallery(bmp: Bitmap) {
        scope.launch {
            saving = true
            try {
                val outUri = withContext(Dispatchers.IO) {
                    ImageOverlayRenderer.saveToGallery(context, bmp)
                }
                if (translatedBitmap === bmp) {
                    savedOutputUri = outUri
                }
                statusText = context.getString(R.string.status_saved_to_gallery)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val code = ErrorReporter.recordError(context, "SAVE-GAL", e, "sdk=${Build.VERSION.SDK_INT}")
                statusText = context.getString(R.string.status_error, "[$code] ${e.message ?: ""}")
            } finally {
                saving = false
            }
        }
    }

    val legacyWritePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val bmp = pendingSaveBitmap
        pendingSaveBitmap = null
        if (granted && bmp != null) {
            persistBitmapToGallery(bmp)
        } else if (!granted) {
            statusText = context.getString(R.string.status_save_permission_needed)
        }
    }

    fun saveCurrentToGallery() {
        val bmp = translatedBitmap ?: return
        if (translatedBlocks.isEmpty() || isWorking || savedOutputUri != null) return

        val needsLegacyWrite = Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED

        if (needsLegacyWrite) {
            pendingSaveBitmap = bmp
            legacyWritePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            persistBitmapToGallery(bmp)
        }
    }

    suspend fun performTranslationOnFile(
        file: File,
        rotation: Float,
        forceEnhanced: Boolean
    ) {
        val src = selectedSource ?: saved?.sourceCode ?: return
        val tgt = selectedTarget ?: saved?.targetCode ?: return
        cachedFile = file
        rotationDegrees = rotation
        needsRetranslate = false

        val res = processor.processFile(
            imageFile = file,
            sourceCode = src,
            targetCode = tgt,
            extraRotationDegrees = rotation,
            forceEnhancedOcr = forceEnhanced,
            onStatus = { msg -> statusText = msg }
        )

        val targetDisplay = prefs.displayNameFor(res.targetLang)
        originalBitmap = res.originalBitmap
        translatedBlocks = res.blocks
        savedOutputUri = null
        resetZoom()

        if (src != LanguagePrefs.AUTO_CODE && src == tgt) {
            translatedBitmap = res.originalBitmap
            viewMode = ViewMode.ORIGINAL
            statusText = context.getString(R.string.status_same_languages, targetDisplay)
            return
        }

        if (res.blocks.isEmpty()) {
            translatedBitmap = res.originalBitmap
            viewMode = ViewMode.ORIGINAL
            statusText = when {
                res.totalReadableBlocks == 0 && res.ocrWarningOffline ->
                    context.getString(R.string.status_no_text_ocr_offline)
                res.totalReadableBlocks == 0 ->
                    context.getString(R.string.status_no_text_found)
                res.failedCount > 0 ->
                    context.getString(
                        R.string.status_done_with_failures,
                        prefs.displayNameFor(src),
                        targetDisplay,
                        0,
                        res.failedCount
                    )
                else ->
                    context.getString(R.string.status_already_target, targetDisplay)
            }
            return
        }

        val rendered = withContext(Dispatchers.Default) {
            ImageOverlayRenderer.render(res.originalBitmap, res.blocks)
        }

        translatedBitmap = rendered
        viewMode = ViewMode.TRANSLATED

        val detectedLabel = if (res.detectedSources.isNotEmpty()) {
            res.detectedSources.joinToString(", ") { prefs.displayNameFor(it) }
        } else {
            prefs.displayNameFor(src)
        }

        // Galerijoje automatiskai nesaugoma - vartotojas pirma perziuri ir paspaudzia „Issaugoti i galerija“
        statusText = if (res.failedCount > 0) {
            context.getString(
                R.string.status_done_with_failures,
                detectedLabel,
                targetDisplay,
                res.blocks.size,
                res.failedCount
            )
        } else {
            context.getString(
                R.string.status_done_preview,
                detectedLabel,
                targetDisplay,
                res.blocks.size
            )
        }
    }

    fun runTranslationOnFile(
        file: File,
        rotation: Float = rotationDegrees,
        forceEnhanced: Boolean = enhancedPhotoOcr
    ) {
        if (isWorking) return
        scope.launch {
            busy = true
            try {
                performTranslationOnFile(file, rotation, forceEnhanced)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val code = ErrorReporter.recordError(
                    context,
                    "TRANS-RUN",
                    e,
                    "src=${selectedSource ?: "auto"} tgt=${selectedTarget ?: "?"} ocrPlus=$forceEnhanced rot=$rotation"
                )
                statusText = context.getString(R.string.status_error, "[$code] ${e.message ?: ""}")
            } finally {
                busy = false
            }
        }
    }

    fun cacheAndTranslateUri(uri: Uri) {
        if (isWorking) return
        scope.launch {
            busy = true
            try {
                statusText = context.getString(R.string.status_reading_image)
                val file = processor.cacheUri(uri)
                performTranslationOnFile(file, rotation = 0f, forceEnhanced = enhancedPhotoOcr)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val code = ErrorReporter.recordError(
                    context,
                    "IMG-OPEN",
                    e,
                    "scheme=${uri.scheme ?: "none"} auth=${uri.authority ?: "none"}"
                )
                statusText = context.getString(R.string.status_error, "[$code] ${e.message ?: ""}")
            } finally {
                busy = false
            }
        }
    }

    fun translateLatestScreenshot() {
        if (isWorking) return
        scope.launch {
            val latest = withContext(Dispatchers.IO) {
                OriginalDeleter.findLatestScreenshot(context)
            }
            if (latest != null) {
                cacheAndTranslateUri(latest)
            } else {
                statusText = context.getString(R.string.status_no_screenshots)
            }
        }
    }

    val pickImageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri -> uri?.let { cacheAndTranslateUri(it) } }

    // Atsarginis galerijos parinkiklis senesniems arba nestandartiniams Android modeliams
    val fallbackGetContentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri -> uri?.let { cacheAndTranslateUri(it) } }

    fun openGalleryPicker() {
        try {
            pickImageLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        } catch (_: ActivityNotFoundException) {
            try {
                fallbackGetContentLauncher.launch("image/*")
            } catch (_: ActivityNotFoundException) {
                statusText = context.getString(R.string.err_no_picker)
            }
        } catch (e: Exception) {
            try {
                fallbackGetContentLauncher.launch("image/*")
            } catch (fallbackErr: Exception) {
                val code = ErrorReporter.recordError(context, "PICKER-ERR", fallbackErr, e.javaClass.simpleName)
                statusText = context.getString(R.string.status_error, "[$code] ${context.getString(R.string.err_no_picker)}")
            }
        }
    }

    val mediaPermissions = remember {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES
            )
            else -> arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE
            )
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val hasAnyAccess = results.values.any { it }
        if (hasAnyAccess) {
            translateLatestScreenshot()
        } else {
            statusText = context.getString(R.string.status_permission_needed)
        }
    }

    LaunchedEffect(incomingState, selectedSource, selectedTarget, busy, saving) {
        if (incomingState == null) return@LaunchedEffect
        when (incomingState) {
            is IncomingImageState.Ready -> {
                if (selectedSource != null && selectedTarget != null && !busy && !saving) {
                    onConsumeIncoming()
                    runTranslationOnFile(incomingState.file, rotation = 0f, forceEnhanced = enhancedPhotoOcr)
                }
            }
            is IncomingImageState.Failed -> {
                onConsumeIncoming()
                statusText = context.getString(R.string.status_error, incomingState.message)
            }
        }
    }

    val activeSource = selectedSource ?: saved?.sourceCode
    val activeTarget = selectedTarget ?: saved?.targetCode

    val sourceOptions = remember(languages) {
        listOf(LanguageOption(LanguagePrefs.AUTO_CODE, context.getString(R.string.option_auto))) + languages
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.app_name),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                actions = {
                    TextButton(onClick = { showAbout = true }) {
                        Text(
                            text = stringResource(R.string.btn_about),
                            maxLines = 1
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (activeSource != null && activeTarget != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SearchableLanguageButton(
                        label = stringResource(R.string.label_source_lang),
                        options = sourceOptions,
                        selectedCode = activeSource,
                        modifier = Modifier.weight(1f),
                        onSelect = { code ->
                            selectedSource = code
                            scope.launch { prefs.saveSource(code) }
                            if (cachedFile != null) {
                                needsRetranslate = true
                                statusText = context.getString(
                                    R.string.status_lang_changed,
                                    prefs.displayNameFor(code),
                                    prefs.displayNameFor(activeTarget)
                                )
                            }
                        }
                    )
                    SearchableLanguageButton(
                        label = stringResource(R.string.label_target_lang),
                        options = languages,
                        selectedCode = activeTarget,
                        modifier = Modifier.weight(1f),
                        onSelect = { code ->
                            selectedTarget = code
                            scope.launch { prefs.saveTarget(code) }
                            if (cachedFile != null) {
                                needsRetranslate = true
                                statusText = context.getString(
                                    R.string.status_lang_changed,
                                    prefs.displayNameFor(activeSource),
                                    prefs.displayNameFor(code)
                                )
                            }
                        }
                    )
                }

                Text(
                    text = stringResource(
                        R.string.label_active_direction,
                        prefs.displayNameFor(activeSource),
                        "${prefs.displayNameFor(activeTarget)} ($activeTarget)"
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    modifier = Modifier.weight(1f),
                    enabled = !isWorking,
                    onClick = { openGalleryPicker() }
                ) {
                    Text(
                        stringResource(R.string.btn_pick_image),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    enabled = !isWorking,
                    onClick = {
                        val hasAccess = mediaPermissions.any { perm ->
                            ContextCompat.checkSelfPermission(context, perm) ==
                                PackageManager.PERMISSION_GRANTED
                        }
                        if (hasAccess) {
                            translateLatestScreenshot()
                        } else {
                            permissionLauncher.launch(mediaPermissions)
                        }
                    }
                ) {
                    Text(
                        stringResource(R.string.btn_latest_screenshot),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(
                    selected = enhancedPhotoOcr,
                    enabled = !isWorking,
                    onClick = {
                        val nextEnhanced = !enhancedPhotoOcr
                        enhancedPhotoOcr = nextEnhanced
                        val file = cachedFile
                        if (file != null) {
                            // Paspaudus „Atvirukas / ryskinti OCR+“ ant atidarytos nuotraukos,
                            // ji is karto perverciama perziurai (nesaugant galerijoje)
                            runTranslationOnFile(file, rotationDegrees, forceEnhanced = nextEnhanced)
                        }
                    },
                    label = {
                        Text(
                            stringResource(R.string.chip_enhanced_ocr),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                )
                Spacer(modifier = Modifier.weight(1f))
                if (cachedFile != null) {
                    if (needsRetranslate) {
                        Button(
                            enabled = !isWorking,
                            onClick = {
                                cachedFile?.let {
                                    runTranslationOnFile(it, rotationDegrees, forceEnhanced = enhancedPhotoOcr)
                                }
                            }
                        ) { Text(stringResource(R.string.btn_retranslate)) }
                    } else {
                        TextButton(
                            enabled = !isWorking,
                            onClick = {
                                cachedFile?.let {
                                    runTranslationOnFile(it, rotationDegrees, forceEnhanced = enhancedPhotoOcr)
                                }
                            }
                        ) { Text(stringResource(R.string.btn_retranslate)) }
                    }
                }
            }

            if (isWorking) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(statusText, style = MaterialTheme.typography.bodySmall)

            if (originalBitmap != null || translatedBitmap != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = viewMode == ViewMode.TRANSLATED,
                        onClick = { viewMode = ViewMode.TRANSLATED },
                        label = { Text(stringResource(R.string.btn_show_translated)) }
                    )
                    FilterChip(
                        selected = viewMode == ViewMode.ORIGINAL,
                        onClick = { viewMode = ViewMode.ORIGINAL },
                        label = { Text(stringResource(R.string.btn_show_original)) }
                    )
                    FilterChip(
                        selected = viewMode == ViewMode.TEXT,
                        onClick = { viewMode = ViewMode.TEXT },
                        label = { Text(stringResource(R.string.btn_text_view)) }
                    )
                }

                if (viewMode == ViewMode.TEXT) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (translatedBlocks.isEmpty()) {
                            Text(
                                text = stringResource(R.string.hint_no_translated_text),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        } else {
                            SelectionContainer {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    translatedBlocks.forEach { block ->
                                        Column {
                                            Text(
                                                text = prefs.displayNameFor(block.sourceLang),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                            Text(
                                                text = block.translatedText,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Medium
                                            )
                                            HorizontalDivider(modifier = Modifier.padding(top = 8.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    val preview = if (viewMode == ViewMode.ORIGINAL) originalBitmap else translatedBitmap
                    preview?.let { bmp ->
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .clipToBounds()
                                .pointerInput(Unit) {
                                    detectTapGestures(onDoubleTap = { resetZoom() })
                                }
                                .pointerInput(Unit) {
                                    detectTransformGestures { _, pan, gestureZoom, _ ->
                                        val nextZoom = (zoom * gestureZoom).coerceIn(1f, 4f)
                                        zoom = nextZoom
                                        if (nextZoom == 1f) {
                                            offsetX = 0f
                                            offsetY = 0f
                                        } else {
                                            offsetX += pan.x
                                            offsetY += pan.y
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = null,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .graphicsLayer(
                                        scaleX = zoom,
                                        scaleY = zoom,
                                        translationX = offsetX,
                                        translationY = offsetY
                                    )
                            )
                        }
                        Text(
                            text = stringResource(R.string.hint_zoom),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        enabled = !isWorking && cachedFile != null,
                        onClick = {
                            cachedFile?.let {
                                val nextRot = (rotationDegrees + 90f) % 360f
                                runTranslationOnFile(it, rotation = nextRot, forceEnhanced = enhancedPhotoOcr)
                            }
                        }
                    ) { Text(stringResource(R.string.btn_rotate), maxLines = 1, overflow = TextOverflow.Ellipsis) }

                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        enabled = translatedBlocks.isNotEmpty(),
                        onClick = {
                            val combined = translatedBlocks.joinToString("\n\n") { it.translatedText }
                            clipboard.setText(AnnotatedString(combined))
                            statusText = context.getString(R.string.status_copied)
                        }
                    ) { Text(stringResource(R.string.btn_copy_all), maxLines = 1, overflow = TextOverflow.Ellipsis) }

                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        enabled = savedOutputUri != null && !isWorking,
                        onClick = {
                            savedOutputUri?.let { out ->
                                val share = Intent(Intent.ACTION_SEND).apply {
                                    type = "image/png"
                                    putExtra(Intent.EXTRA_STREAM, out)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(share, null))
                            }
                        }
                    ) { Text(stringResource(R.string.btn_share_image), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }

                // Pagrindinis mygtukas apacioje - issaugoti tik po perziuros
                if (translatedBitmap != null && translatedBlocks.isNotEmpty()) {
                    if (savedOutputUri != null) {
                        OutlinedButton(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                            enabled = false,
                            onClick = {}
                        ) {
                            Text(
                                text = stringResource(R.string.btn_saved_gallery),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    } else {
                        Button(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                            enabled = !isWorking,
                            onClick = { saveCurrentToGallery() }
                        ) {
                            Text(
                                text = stringResource(
                                    if (saving) R.string.status_saving else R.string.btn_save_gallery
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            } else {
                Spacer(modifier = Modifier.weight(1f))
            }
        }
    }

    if (showAbout) {
        AboutDialog(
            sourceLang = activeSource ?: LanguagePrefs.AUTO_CODE,
            targetLang = activeTarget ?: "en",
            enhancedOcr = enhancedPhotoOcr,
            onDismiss = { showAbout = false }
        )
    }
}

@Composable
private fun AboutDialog(
    sourceLang: String,
    targetLang: String,
    enhancedOcr: Boolean,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val appName = stringResource(R.string.app_name)
    val bugEmail = stringResource(R.string.about_bug_email)

    val (versionName, versionCode) = remember(context) {
        try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            (info.versionName ?: "2.0") to code
        } catch (_: Exception) {
            "2.0" to 7L
        }
    }

    var latestError by remember { mutableStateOf(ErrorReporter.getLatestSummary(context)) }
    var userNotes by remember { mutableStateOf("") }
    var feedbackMessage by remember { mutableStateOf<String?>(null) }

    fun sendBugReportEmail() {
        val codeTag = latestError?.code
        val subject = if (!codeTag.isNullOrBlank()) {
            context.getString(R.string.about_email_subject_code, appName, versionName, codeTag)
        } else {
            context.getString(R.string.about_email_subject, appName, versionName)
        }
        val body = ErrorReporter.buildReportBody(
            context = context,
            appName = appName,
            versionName = versionName,
            versionCode = versionCode,
            sourceLang = sourceLang,
            targetLang = targetLang,
            enhancedOcr = enhancedOcr,
            userNotes = userNotes,
            forEmailIntent = true
        )
        val mailIntent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.fromParts("mailto", bugEmail, null)
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
        }
        try {
            context.startActivity(mailIntent)
            feedbackMessage = null
        } catch (_: Exception) {
            val fullReport = ErrorReporter.buildReportBody(
                context = context,
                appName = appName,
                versionName = versionName,
                versionCode = versionCode,
                sourceLang = sourceLang,
                targetLang = targetLang,
                enhancedOcr = enhancedOcr,
                userNotes = userNotes,
                forEmailIntent = false
            )
            clipboard.setText(AnnotatedString("$bugEmail\n$subject\n\n$fullReport"))
            feedbackMessage = context.getString(R.string.status_no_email_app, bugEmail)
        }
    }

    fun copyFullReport() {
        val fullReport = ErrorReporter.buildReportBody(
            context = context,
            appName = appName,
            versionName = versionName,
            versionCode = versionCode,
            sourceLang = sourceLang,
            targetLang = targetLang,
            enhancedOcr = enhancedOcr,
            userNotes = userNotes,
            forEmailIntent = false
        )
        clipboard.setText(AnnotatedString(fullReport))
        feedbackMessage = context.getString(R.string.status_report_copied)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.about_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = appName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(R.string.about_version, "$versionName ($versionCode)"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Text(
                    text = stringResource(R.string.about_author),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium
                )

                HorizontalDivider()

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.about_bug_report_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = stringResource(R.string.about_bug_report_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Surface(
                        color = if (latestError != null) {
                            MaterialTheme.colorScheme.errorContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val current = latestError
                            Column(modifier = Modifier.weight(1f)) {
                                if (current != null) {
                                    Text(
                                        text = stringResource(
                                            if (current.isCrash) R.string.about_log_saved_crash
                                            else R.string.about_log_saved_error,
                                            current.code,
                                            current.timestamp
                                        ),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    if (current.summary.isNotBlank()) {
                                        Text(
                                            text = current.summary,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onErrorContainer,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                } else {
                                    Text(
                                        text = stringResource(R.string.about_log_none),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            if (current != null) {
                                TextButton(
                                    onClick = {
                                        ErrorReporter.clearLogs(context)
                                        latestError = null
                                        feedbackMessage = context.getString(R.string.status_log_cleared)
                                    }
                                ) {
                                    Text(
                                        text = stringResource(R.string.btn_clear_log),
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }

                    OutlinedTextField(
                        value = userNotes,
                        onValueChange = { userNotes = it },
                        label = { Text(stringResource(R.string.about_notes_label)) },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Text(
                        text = bugEmail,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { sendBugReportEmail() }
                    )

                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { sendBugReportEmail() }
                    ) {
                        Text(
                            text = stringResource(R.string.btn_send_email),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            onClick = { copyFullReport() },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.btn_copy_report),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                clipboard.setText(AnnotatedString(bugEmail))
                                feedbackMessage = context.getString(R.string.status_email_copied, bugEmail)
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.btn_copy_email),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    feedbackMessage?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.btn_close))
            }
        }
    )
}

@Composable
private fun SearchableLanguageButton(
    label: String,
    options: List<LanguageOption>,
    selectedCode: String,
    modifier: Modifier = Modifier,
    onSelect: (String) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val selected = options.firstOrNull { it.code == selectedCode }
    val selectedText = selected?.label() ?: selectedCode

    OutlinedButton(
        onClick = {
            query = ""
            open = true
        },
        modifier = modifier.heightIn(min = 54.dp),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = selectedText,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }

    if (open) {
        val filtered = remember(options, query) {
            val q = query.trim().lowercase()
            if (q.isEmpty()) options
            else options.filter {
                it.displayName.lowercase().contains(q) ||
                    it.nativeName.lowercase().contains(q) ||
                    it.code.lowercase().contains(q)
            }
        }

        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(label) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        placeholder = { Text(stringResource(R.string.label_search_lang)) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp)
                    ) {
                        items(filtered, key = { it.code }) { opt ->
                            val isSelected = opt.code == selectedCode
                            val subtitle = if (opt.nativeName.isNotBlank() && opt.nativeName != opt.displayName) {
                                "${opt.nativeName} · ${opt.code}"
                            } else if (opt.code != LanguagePrefs.AUTO_CODE) {
                                opt.code
                            } else ""

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        onSelect(opt.code)
                                        open = false
                                    }
                                    .padding(vertical = 10.dp, horizontal = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = opt.displayName,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                        color = if (isSelected) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurface
                                    )
                                    if (subtitle.isNotEmpty()) {
                                        Text(
                                            text = subtitle,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                if (isSelected) {
                                    Text("✓", color = MaterialTheme.colorScheme.primary)
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { open = false }) {
                    Text(stringResource(R.string.btn_close))
                }
            }
        )
    }
}

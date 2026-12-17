/*
 * Copyright 2026 Flash Team
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.stickers.manage

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.signal.mediasend.EditorState
import org.signal.mediasend.screens.edit.video.VideoTrimData
import org.signal.mediasend.screens.edit.video.trim.VideoTrimBar
import org.signal.mediasend.screens.edit.video.trim.VideoTrimBarAction
import org.signal.mediasend.screens.edit.video.trim.VideoTrimBarEvents
import org.signal.mediasend.screens.edit.video.trim.VideoTrimBarPresenter
import org.signal.core.ui.compose.DropdownMenus
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.supabase.CipherBackend
import org.thoughtcrime.securesms.supabase.CipherReportUi

private const val STICKER_MAX_TRIM_MS = 7000L
private const val STICKER_MAX_TRIM_US = STICKER_MAX_TRIM_MS * 1000L

private data class PickedSticker(
  val localId: String = java.util.UUID.randomUUID().toString(),
  val uri: Uri? = null,
  val remoteId: String? = null,
  val objectPath: String? = null,
  val isVideo: Boolean = false,
  val isGif: Boolean = false,
  val isAnimatedWebP: Boolean = false,
  val durationMs: Long = 0,
  var trimStartMs: Long = 0,
  var trimEndMs: Long = 0,
  var emoji: String = "",
  var preview: Bitmap? = null
)

/**
 * WhatsApp-style sticker pack creation inside the original Stickers
 * management screen: name/author, add images or videos (animated,
 * trimmed to 7 seconds), emoji, reorder, publish, share pack link.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CipherStickerCreatorSheet(
  onDismiss: () -> Unit,
  /** Media shared from the original media viewer's "Create sticker". */
  initialMediaUri: Uri? = null,
  initialContentType: String? = null
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var title by remember { mutableStateOf("") }
  var author by remember { mutableStateOf("") }
  var description by remember { mutableStateOf("") }
  var publish by remember { mutableStateOf(true) }
  var busy by remember { mutableStateOf(false) }
  var editing by remember { mutableStateOf<CipherBackend.CipherStickerPack?>(null) }
  val picked = remember { mutableStateListOf<PickedSticker>() }
  var myPacks by remember { mutableStateOf<List<CipherBackend.CipherStickerPack>>(emptyList()) }
  var coverBitmaps by remember { mutableStateOf<Map<String, Bitmap>>(emptyMap()) }
  var refreshTick by remember { mutableStateOf(0) }

  fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_LONG).show()

  LaunchedEffect(refreshTick) {
    runCatching {
      CipherBackend.syncCipherStickerPacks(context)
      val packs = CipherBackend.listCipherStickerPacks(context)
      myPacks = packs.filter { it.mine }
      // Published packs of everyone live in Stickers > All now; the
      // creator sheet only manages the owner's own packs.
      coverBitmaps = myPacks.mapNotNull { pack ->
        val path = pack.coverPath ?: return@mapNotNull null
        val bmp = runCatching {
          val bytes = CipherBackend.downloadCipherSticker(context, path)
          BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull() ?: return@mapNotNull null
        pack.id to bmp
      }.toMap()
    }
  }

  // Prefilled from the media viewer: same crop/adjust (transparent 512
  // canvas / 7s animated trim) as picking the file here.
  LaunchedEffect(initialMediaUri) {
    val uri = initialMediaUri ?: return@LaunchedEffect
    val item = withContext(Dispatchers.IO) { probePicked(context, uri, initialContentType) }
    if (item != null) {
      if (picked.none { it.uri == uri }) picked.add(0, item)
    } else {
      toast(context.getString(R.string.CipherStickers__unsupported))
    }
  }

  // Original media picker (visual media grid, multi-select images +
  // videos incl. GIF/WebP) instead of the slow phone file manager.
  val picker = rememberLauncherForActivityResult(
    ActivityResultContracts.PickMultipleVisualMedia(30)
  ) { uris ->
    if (uris.isEmpty()) return@rememberLauncherForActivityResult
    scope.launch {
      for (uri in uris.take(30)) {
        val item = withContext(Dispatchers.IO) { probePicked(context, uri) }
        if (item != null) picked.add(item) else toast(context.getString(R.string.CipherStickers__unsupported))
      }
    }
  }

  ModalBottomSheet(onDismissRequest = onDismiss) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .heightIn(max = 720.dp)
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 24.dp, vertical = 8.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
      Text(
        text = stringResource(
          if (editing == null) R.string.CipherStickers__create_pack
          else R.string.CipherStickers__edit_pack
        ),
        style = MaterialTheme.typography.titleLarge
      )
      OutlinedTextField(
        value = title, onValueChange = { title = it.take(80) },
        label = { Text(stringResource(R.string.CipherStickers__pack_name)) },
        singleLine = true, modifier = Modifier.fillMaxWidth()
      )
      OutlinedTextField(
        value = author, onValueChange = { author = it.take(80) },
        label = { Text(stringResource(R.string.CipherStickers__author)) },
        singleLine = true, modifier = Modifier.fillMaxWidth()
      )
      OutlinedTextField(
        value = description, onValueChange = { description = it.take(500) },
        label = { Text(stringResource(R.string.CipherStickers__description)) },
        modifier = Modifier.fillMaxWidth()
      )

      if (picked.isNotEmpty()) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
          itemsIndexed(picked) { index, item ->
            Column(
              horizontalAlignment = Alignment.CenterHorizontally,
              modifier = Modifier.size(width = 96.dp, height = 150.dp)
            ) {
              val bmp = item.preview
              if (bmp != null) {
                Image(
                  bitmap = bmp.asImageBitmap(), contentDescription = null,
                  modifier = Modifier.size(80.dp).clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                )
              } else {
                Spacer(
                  Modifier.size(80.dp).clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                )
              }
              if (item.isVideo || item.isGif || item.isAnimatedWebP) {
                Text(
                  text = stringResource(R.string.CipherStickers__animated),
                  style = MaterialTheme.typography.labelSmall
                )
              }
              Row {
                TextButton(onClick = {
                  if (index > 0) { picked.removeAt(index); picked.add(index - 1, item) }
                }) { Text("‹") }
                TextButton(onClick = { picked.removeAt(index) }) { Text("✕") }
                TextButton(onClick = {
                  if (index < picked.lastIndex) { picked.removeAt(index); picked.add(index + 1, item) }
                }) { Text("›") }
              }
            }
          }
        }
        // Emoji + video trim for the first selected item needing it, and
        // per-item controls below keep the sheet in the original design.
        picked.forEachIndexed { index, item ->
          key(item.localId) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
              Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${index + 1}.", style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                  value = item.emoji,
                  onValueChange = { v ->
                    val current = picked.indexOfFirst { it.localId == item.localId }
                    if (current >= 0) picked[current] = picked[current].copy(emoji = v.take(8))
                  },
                  label = { Text(stringResource(R.string.CipherStickers__emoji)) },
                  singleLine = true,
                  modifier = Modifier.padding(start = 8.dp).size(width = 110.dp, height = 56.dp)
                )
              }
              val itemUri = item.uri
              if ((item.isVideo || item.isGif) && item.durationMs > 0 && itemUri != null) {
                Text(
                  text = stringResource(R.string.CipherStickers__trim_7s),
                  style = MaterialTheme.typography.labelMedium
                )
                // The exact trim slider Story creation shows: the original
                // media-send edit screen's VideoTrimBar + presenter (there is
                // no separate Story trim component in the app), with the
                // story window cap replaced by the 7 second sticker cap.
                // Top padding leaves room for its floating handle timestamp.
                StickerStoryTrimBar(
                  localId = item.localId,
                  uri = itemUri,
                  durationMs = item.durationMs,
                  initialStartMs = item.trimStartMs,
                  initialEndMs = item.trimEndMs,
                  modifier = Modifier.padding(top = 24.dp),
                  onTrimChanged = { localId, startMs, endMs ->
                    picked.firstOrNull { it.localId == localId }?.let { current ->
                      current.trimStartMs = startMs
                      current.trimEndMs = endMs
                    }
                  },
                  onSeek = { localId, positionMs ->
                    val current = picked.firstOrNull { it.localId == localId }
                    if (current != null) {
                      scope.launch {
                        val frame = withContext(Dispatchers.IO) { frameAt(context, current, positionMs) }
                        if (frame != null) {
                          val at = picked.indexOfFirst { it.localId == localId }
                          if (at >= 0) picked[at] = picked[at].copy(preview = frame)
                        }
                      }
                    }
                  }
                )
              }
            }
          }
        }
      }

      OutlinedButton(
        onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
        modifier = Modifier.fillMaxWidth()
      ) {
        Text(stringResource(R.string.CipherStickers__add_stickers))
      }

      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
          text = stringResource(R.string.CipherStickers__publish),
          modifier = Modifier.weight(1f)
        )
        Switch(checked = publish, onCheckedChange = { publish = it })
      }

      Button(
        enabled = !busy && title.isNotBlank() && picked.isNotEmpty(),
        onClick = {
          busy = true
          scope.launch {
            runCatching {
              val pack = editing ?: CipherBackend.createCipherStickerPack(
                context, title, author.ifBlank { "Cipher" }, description
              )
              var coverPath = pack.coverPath
              picked.forEachIndexed { index, item ->
                if (item.remoteId != null) return@forEachIndexed
                val uri = item.uri ?: return@forEachIndexed
                val bytes = withContext(Dispatchers.IO) {
                  when {
                    item.isAnimatedWebP -> CipherStickerMedia.animatedWebPPassthrough(context, uri)
                    item.isGif -> CipherStickerMedia.animatedWebPFromGif(context, uri, item.trimStartMs, item.trimEndMs)
                    item.isVideo -> CipherStickerMedia.animatedWebP(context, uri, item.trimStartMs, item.trimEndMs)
                    else -> CipherStickerMedia.staticWebP(context, uri)
                  }
                }
                val uploaded = CipherBackend.uploadCipherSticker(
                  context, pack.id, bytes, item.emoji.ifBlank { null }, index
                )
                if (coverPath == null) coverPath = uploaded.objectPath
              }
              val updated = CipherBackend.updateCipherStickerPack(
                context, pack, title, author.ifBlank { "Cipher" }, description, coverPath
              )
              // Persist order for existing stickers after moves.
              val remoteIds = picked.mapNotNull { it.remoteId }
              if (remoteIds.isNotEmpty()) {
                runCatching { CipherBackend.reorderCipherStickers(context, pack.id, remoteIds) }
              }
              CipherBackend.setCipherStickerPackPublished(context, pack.id, publish)
              CipherBackend.installCipherStickerPack(context, pack.id)
              CipherBackend.materializeCipherStickerPack(
                context, updated.copy(published = publish), installed = true
              )
              updated
            }.onSuccess { pack ->
              toast(context.getString(R.string.CipherStickers__saved))
              editing = pack
              refreshTick++
            }.onFailure { toast(it.message ?: "Error") }
            busy = false
          }
        },
        modifier = Modifier.fillMaxWidth()
      ) {
        if (busy) CircularProgressIndicator(Modifier.size(20.dp))
        else Text(
          stringResource(
            if (editing == null) R.string.CipherStickers__create_and_publish
            else R.string.CipherStickers__save
          )
        )
      }

      if (myPacks.isNotEmpty()) {
        // My packs in the exact original Stickers list row design:
        // 56dp cover, title + verified badge, author, status, and the
        // original dropdown menu for actions. Theme colors only, so it
        // follows Cipher light/dark like the management list.
        Text(
          text = stringResource(R.string.CipherStickers__my_packs),
          style = MaterialTheme.typography.titleSmall,
          color = MaterialTheme.colorScheme.onSurface,
          modifier = Modifier.padding(top = 8.dp)
        )
        myPacks.forEach { pack ->
          key(pack.id) {
            val menuController = remember { DropdownMenus.MenuController() }
            Row(
              verticalAlignment = Alignment.CenterVertically,
              modifier = Modifier
                .fillMaxWidth()
                .background(
                  color = MaterialTheme.colorScheme.surface,
                  shape = RoundedCornerShape(18.dp)
                )
                .padding(vertical = 10.dp)
            ) {
              val cover = coverBitmaps[pack.id]
              if (cover != null) {
                Image(
                  bitmap = cover.asImageBitmap(),
                  contentDescription = null,
                  modifier = Modifier.padding(end = 16.dp).size(56.dp)
                )
              } else {
                Spacer(
                  Modifier.padding(end = 16.dp).size(56.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                )
              }
              Column(Modifier.weight(1f)) {
                PackTitleWithBadge(pack.title, pack.isVerified)
                Text(
                  text = pack.author,
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                  text = stringResource(
                    when {
                      pack.suspended -> R.string.CipherStickers__suspended
                      pack.published -> R.string.CipherStickers__published
                      else -> R.string.CipherStickers__draft
                    }
                  ),
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant
                )
              }
              Box {
                IconButton(onClick = { menuController.show() }) {
                  Icon(
                    imageVector = ImageVector.vectorResource(R.drawable.symbol_more_vertical),
                    contentDescription = stringResource(R.string.CipherStickers__more_actions),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                  )
                }
                DropdownMenus.Menu(
                  controller = menuController,
                  offsetX = 0.dp,
                  offsetY = 12.dp,
                  modifier = Modifier.background(SignalTheme.colors.colorSurface2)
                ) {
                  if (editing?.id != pack.id && picked.any { it.remoteId == null }) {
                    MyPackMenuItem(
                      icon = ImageVector.vectorResource(R.drawable.symbol_plus_circle_24),
                      text = stringResource(R.string.CipherStickers__add_to_pack)
                    ) {
                      menuController.hide()
                      val fresh = picked.filter { it.remoteId == null }
                      editing = pack; title = pack.title; author = pack.author
                      description = pack.description.orEmpty(); publish = pack.published
                      picked.clear(); picked.addAll(fresh)
                      scope.launch {
                        runCatching {
                          val existing = CipherBackend.listCipherStickers(context, pack.id).map { st ->
                            val bmp = runCatching {
                              val bytes = CipherBackend.downloadCipherSticker(context, st.objectPath)
                              BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            }.getOrNull()
                            PickedSticker(
                              remoteId = st.id, objectPath = st.objectPath,
                              emoji = st.emoji.orEmpty(), preview = bmp
                            )
                          }
                          picked.addAll(0, existing)
                        }
                      }
                    }
                  }
                  MyPackMenuItem(
                    icon = ImageVector.vectorResource(
                      org.signal.core.ui.R.drawable.symbol_edit_24
                    ),
                    text = stringResource(R.string.CipherStickers__edit)
                  ) {
                    menuController.hide()
                    editing = pack; title = pack.title; author = pack.author
                    description = pack.description.orEmpty(); publish = pack.published
                    picked.clear()
                    scope.launch {
                      runCatching {
                        CipherBackend.listCipherStickers(context, pack.id).forEach { st ->
                          val bmp = runCatching {
                            val bytes = CipherBackend.downloadCipherSticker(context, st.objectPath)
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                          }.getOrNull()
                          picked.add(
                            PickedSticker(
                              remoteId = st.id, objectPath = st.objectPath,
                              emoji = st.emoji.orEmpty(), preview = bmp
                            )
                          )
                        }
                      }
                    }
                  }
                  MyPackMenuItem(
                    icon = SignalIcons.Link.imageVector,
                    text = stringResource(R.string.CipherStickers__share)
                  ) {
                    menuController.hide()
                    val activity = context as? androidx.fragment.app.FragmentActivity
                    if (activity != null) {
                      CipherStickerPackShareBottomSheet.show(
                        activity.supportFragmentManager, pack
                      )
                    }
                  }
                  MyPackMenuItem(
                    icon = ImageVector.vectorResource(
                      if (pack.published) {
                        org.signal.core.ui.R.drawable.symbol_visible_slash_24
                      } else {
                        org.signal.core.ui.R.drawable.symbol_visible_24
                      }
                    ),
                    text = stringResource(
                      if (pack.published) R.string.CipherStickers__unpublish
                      else R.string.CipherStickers__publish
                    )
                  ) {
                    menuController.hide()
                    scope.launch {
                      runCatching {
                        CipherBackend.setCipherStickerPackPublished(context, pack.id, !pack.published)
                        CipherBackend.syncCipherStickerPacks(context)
                      }.onSuccess { refreshTick++ }
                        .onFailure { toast(it.message ?: "Error") }
                    }
                  }
                  MyPackMenuItem(
                    icon = SignalIcons.Trash.imageVector,
                    text = stringResource(R.string.CipherStickers__delete)
                  ) {
                    menuController.hide()
                    scope.launch {
                      runCatching {
                        CipherBackend.deleteCipherStickerPack(context, pack.id)
                        CipherBackend.syncCipherStickerPacks(context)
                      }.onSuccess { refreshTick++ }
                        .onFailure { toast(it.message ?: "Error") }
                    }
                  }
                }
              }
            }
          }
        }
      }

      Spacer(Modifier.height(24.dp))
    }
  }
}

@Composable
private fun MyPackMenuItem(icon: ImageVector, text: String, onClick: () -> Unit) {
  DropdownMenus.Item(
    contentPadding = androidx.compose.foundation.layout.PaddingValues(
      horizontal = 16.dp, vertical = 12.dp
    ),
    text = {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(24.dp))
        Text(text = text, modifier = Modifier.padding(horizontal = 16.dp))
      }
    },
    onClick = onClick
  )
}

@Composable
private fun PackTitleWithBadge(title: String, isVerified: Boolean) {
  Row(verticalAlignment = Alignment.CenterVertically) {
    Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
    if (isVerified) {
      Image(
        painter = painterResource(R.drawable.ic_official_20),
        contentDescription = stringResource(R.string.CipherStickers__verified),
        modifier = Modifier.padding(start = 4.dp).size(18.dp)
      )
    }
  }
}

/**
 * Hosts the original Story trim slider ([VideoTrimBar] driven by
 * [VideoTrimBarPresenter], exactly as the media-send edit screen hosts it for
 * Story creation) for one picked video/GIF: thumbnail strip, trim handles
 * with floating timestamps, and playhead drag/tap. The selection window is
 * capped at 7 seconds (the presenter's own minimum range is 0.5 seconds);
 * dragging one handle past the cap pulls the other along, as in Story.
 */
@Composable
private fun StickerStoryTrimBar(
  localId: String,
  uri: Uri,
  durationMs: Long,
  initialStartMs: Long,
  initialEndMs: Long,
  modifier: Modifier = Modifier,
  onTrimChanged: (localId: String, startMs: Long, endMs: Long) -> Unit,
  onSeek: (localId: String, positionMs: Long) -> Unit
) {
  val scope = rememberCoroutineScope()
  val presenter = remember(localId, uri) { VideoTrimBarPresenter(scope) }
  val state by presenter.state.collectAsState()
  val currentOnTrimChanged by rememberUpdatedState(onTrimChanged)
  val currentOnSeek by rememberUpdatedState(onSeek)

  LaunchedEffect(presenter, uri) {
    // Same initial window Story gets from EditorState.VideoTrim.forVideo,
    // with the 7 second sticker cap; a stored trim is clamped to it instead.
    val editorState = if (initialEndMs > initialStartMs) {
      EditorState.VideoTrim(
        videoTrimData = VideoTrimData(
          isDurationEdited = initialStartMs > 0 || initialEndMs < durationMs,
          totalInputDurationUs = durationMs * 1000L,
          startTimeUs = initialStartMs * 1000L,
          endTimeUs = initialEndMs * 1000L
        ),
        maxDurationUs = STICKER_MAX_TRIM_US
      ).clampToMaxDuration(STICKER_MAX_TRIM_US, preserveStartTime = true)
    } else {
      EditorState.VideoTrim.forVideo(durationMs * 1000L, STICKER_MAX_TRIM_US)
    }
    presenter.onEvent(VideoTrimBarEvents.SourceChanged(uri))
    presenter.onEvent(
      VideoTrimBarEvents.TrimDataChanged(uri, editorState.videoTrimData, STICKER_MAX_TRIM_US)
    )
    // Keep the picked item's stored window in sync with the clamped initial one.
    currentOnTrimChanged(
      localId,
      editorState.videoTrimData.startTimeUs / 1000L,
      editorState.videoTrimData.endTimeUs / 1000L
    )
  }

  LaunchedEffect(presenter) {
    presenter.actions.collect { action ->
      when (action) {
        is VideoTrimBarAction.TrimChanged -> {
          if (action.uri == uri) {
            currentOnTrimChanged(
              localId,
              action.videoTrimData.startTimeUs / 1000L,
              action.videoTrimData.endTimeUs / 1000L
            )
            if (action.editingComplete) {
              currentOnSeek(localId, action.videoTrimData.startTimeUs / 1000L)
            }
          }
        }
        is VideoTrimBarAction.Seek -> {
          if (action.uri == uri && action.editingComplete) {
            currentOnSeek(localId, action.positionUs / 1000L)
          }
        }
      }
    }
  }

  VideoTrimBar(
    state = state,
    onEvent = presenter::onEvent,
    modifier = modifier
  )
}

/** Preview frame at [positionMs] for a picked video/GIF, for playhead seeks. */
private fun frameAt(context: Context, item: PickedSticker, positionMs: Long): Bitmap? {
  val uri = item.uri ?: return null
  return runCatching {
    when {
      item.isGif -> {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
          ?: return null
        @Suppress("DEPRECATION")
        val movie = android.graphics.Movie.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val frame = Bitmap.createBitmap(
          maxOf(1, movie.width()), maxOf(1, movie.height()), Bitmap.Config.ARGB_8888
        )
        @Suppress("DEPRECATION")
        movie.setTime(positionMs.toInt())
        @Suppress("DEPRECATION")
        movie.draw(Canvas(frame), 0f, 0f)
        frame
      }
      item.isVideo -> {
        val retriever = MediaMetadataRetriever()
        try {
          retriever.setDataSource(context, uri)
          retriever.getFrameAtTime(positionMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
        } finally {
          runCatching { retriever.release() }
        }
      }
      else -> null
    }
  }.getOrNull()
}

private fun probePicked(
  context: Context, uri: Uri, contentTypeHint: String? = null
): PickedSticker? {
  val mime = contentTypeHint?.takeIf { it.isNotBlank() }
    ?: context.contentResolver.getType(uri).orEmpty()
  return when {
    mime == "image/gif" -> {
      val bytes = runCatching {
        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
      }.getOrNull() ?: return null
      @Suppress("DEPRECATION")
      val movie = android.graphics.Movie.decodeByteArray(bytes, 0, bytes.size)
        ?: return null
      val duration = movie.duration().toLong()
      if (duration <= 0) {
        // Single-frame GIF: treat as a still image.
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        return PickedSticker(uri = uri, preview = bmp)
      }
      val frame = Bitmap.createBitmap(
        maxOf(1, movie.width()), maxOf(1, movie.height()), Bitmap.Config.ARGB_8888
      )
      @Suppress("DEPRECATION")
      movie.setTime(0)
      @Suppress("DEPRECATION")
      movie.draw(Canvas(frame), 0f, 0f)
      PickedSticker(
        uri = uri, isGif = true, durationMs = duration,
        trimEndMs = minOf(duration, STICKER_MAX_TRIM_MS), preview = frame
      )
    }
    mime.startsWith("video/") -> {
      val retriever = MediaMetadataRetriever()
      try {
        retriever.setDataSource(context, uri)
        val duration = retriever.extractMetadata(
          MediaMetadataRetriever.METADATA_KEY_DURATION
        )?.toLongOrNull() ?: 0L
        if (duration <= 0) return null
        val frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        PickedSticker(
          uri = uri, isVideo = true, durationMs = duration,
          trimEndMs = minOf(duration, STICKER_MAX_TRIM_MS), preview = frame
        )
      } catch (e: Exception) {
        null
      } finally {
        runCatching { retriever.release() }
      }
    }
    mime == "image/webp" -> {
      val bytes = runCatching {
        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
      }.getOrNull() ?: return null
      val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
      if (CipherStickerMedia.isAnimatedWebP(bytes)) {
        PickedSticker(uri = uri, isAnimatedWebP = true, preview = bmp)
      } else {
        PickedSticker(uri = uri, preview = bmp)
      }
    }
    mime.startsWith("image/") -> {
      val bmp = runCatching {
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
      }.getOrNull() ?: return null
      PickedSticker(uri = uri, preview = bmp)
    }
    else -> null
  }
}

/** Static + animated (video, max 7s) sticker conversion to WebP. */
object CipherStickerMedia {

  /** True when the WebP carries an ANIM chunk (animated WebP). */
  fun isAnimatedWebP(bytes: ByteArray): Boolean {
    if (bytes.size < 21) return false
    if (String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF") return false
    if (String(bytes, 8, 4, Charsets.US_ASCII) != "WEBP") return false
    var offset = 12
    while (offset + 8 <= bytes.size) {
      val type = String(bytes, offset, 4, Charsets.US_ASCII)
      if (type == "ANIM" || type == "ANMF") return true
      val size = (bytes[offset + 4].toInt() and 0xFF) or
        ((bytes[offset + 5].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 6].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 7].toInt() and 0xFF) shl 24)
      if (size < 0) return false
      offset += 8 + size + (size % 2)
    }
    return false
  }

  /** Animated WebP is already a valid animated sticker: keep as-is. */
  fun animatedWebPPassthrough(context: Context, uri: Uri): ByteArray {
    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
      ?: throw IllegalStateException("Could not read image")
    if (bytes.size > 1024 * 1024) throw IllegalStateException("Animated sticker is larger than 1 MB")
    return bytes
  }

  fun staticWebP(context: Context, uri: Uri): ByteArray {
    val source = context.contentResolver.openInputStream(uri)?.use {
      BitmapFactory.decodeStream(it)
    } ?: throw IllegalStateException("Could not read image")
    for ((size, quality) in listOf(512 to 85, 512 to 65, 384 to 60, 320 to 50)) {
      val bytes = encodeWebP(fitOnCanvas(source, size), quality)
      if (bytes.size <= 1024 * 1024) return bytes
    }
    throw IllegalStateException("Sticker is larger than 1 MB")
  }

  fun animatedWebP(context: Context, uri: Uri, trimStartMs: Long, trimEndMs: Long): ByteArray {
    val retriever = MediaMetadataRetriever()
    try {
      retriever.setDataSource(context, uri)
      val durationMs = retriever.extractMetadata(
        MediaMetadataRetriever.METADATA_KEY_DURATION
      )?.toLongOrNull() ?: throw IllegalStateException("Could not read video")
      val (startMs, clipMs) = trimWindowMs(durationMs, trimStartMs, trimEndMs)
      if (clipMs < 300) throw IllegalStateException("Video is too short")
      // 10fps max, then lower fps/quality/size until under the 1MB cap.
      for ((fps, size, quality) in listOf(
        Triple(10, 512, 70), Triple(8, 384, 60), Triple(6, 320, 50), Triple(5, 256, 45)
      )) {
        val frameCount = maxOf(2, (clipMs * fps / 1000).toInt())
        val frames = mutableListOf<ByteArray>()
        for (i in 0 until frameCount) {
          val atUs = (startMs + clipMs * i / frameCount) * 1000
          val frame = retriever.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST)
            ?: continue
          frames.add(encodeWebP(fitOnCanvas(frame, size), quality))
        }
        if (frames.size < 2) continue
        val muxed = muxAnimatedWebP(frames, size, size, 1000 / fps)
        if (muxed.size <= 1024 * 1024) return muxed
      }
      throw IllegalStateException("Animated sticker is larger than 1 MB")
    } finally {
      runCatching { retriever.release() }
    }
  }

  /** Animated WebP from a GIF, trimmed to max 7 seconds like video. */
  fun animatedWebPFromGif(context: Context, uri: Uri, trimStartMs: Long, trimEndMs: Long): ByteArray {
    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
      ?: throw IllegalStateException("Could not read GIF")
    @Suppress("DEPRECATION")
    val movie = android.graphics.Movie.decodeByteArray(bytes, 0, bytes.size)
      ?: throw IllegalStateException("Could not read GIF")
    val durationMs = movie.duration().toLong()
    if (durationMs <= 0) throw IllegalStateException("GIF is too short")
    val (startMs, clipMs) = trimWindowMs(durationMs, trimStartMs, trimEndMs)
    if (clipMs < 300) throw IllegalStateException("GIF is too short")
    for ((fps, size, quality) in listOf(
      Triple(10, 512, 70), Triple(8, 384, 60), Triple(6, 320, 50), Triple(5, 256, 45)
    )) {
      val frameCount = maxOf(2, (clipMs * fps / 1000).toInt())
      val frames = mutableListOf<ByteArray>()
      for (i in 0 until frameCount) {
        val frame = Bitmap.createBitmap(
          maxOf(1, movie.width()), maxOf(1, movie.height()), Bitmap.Config.ARGB_8888
        )
        @Suppress("DEPRECATION")
        movie.setTime((startMs + clipMs * i / frameCount).toInt())
        @Suppress("DEPRECATION")
        movie.draw(Canvas(frame), 0f, 0f)
        frames.add(encodeWebP(fitOnCanvas(frame, size), quality))
      }
      if (frames.size < 2) continue
      val muxed = muxAnimatedWebP(frames, size, size, 1000 / fps)
      if (muxed.size <= 1024 * 1024) return muxed
    }
    throw IllegalStateException("Animated sticker is larger than 1 MB")
  }

  /**
   * Normalizes a stored trim window to (start, clip length): inside the
   * source, at most 7 seconds. An unset/invalid end means "7 seconds from
   * the start" (or to the end of the source, whichever comes first).
   */
  private fun trimWindowMs(durationMs: Long, trimStartMs: Long, trimEndMs: Long): Pair<Long, Long> {
    val startMs = trimStartMs.coerceIn(0, maxOf(0, durationMs - 1))
    var endMs = if (trimEndMs > startMs) trimEndMs else minOf(durationMs, startMs + STICKER_MAX_TRIM_MS)
    endMs = endMs.coerceIn(startMs + 1, durationMs)
    if (endMs - startMs > STICKER_MAX_TRIM_MS) endMs = startMs + STICKER_MAX_TRIM_MS
    return startMs to (endMs - startMs)
  }

  private fun fitOnCanvas(source: Bitmap, size: Int): Bitmap {
    val canvasBitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(canvasBitmap)
    val scale = minOf(size.toFloat() / source.width, size.toFloat() / source.height)
    val w = (source.width * scale).toInt().coerceAtLeast(1)
    val h = (source.height * scale).toInt().coerceAtLeast(1)
    val left = (size - w) / 2
    val top = (size - h) / 2
    canvas.drawBitmap(source, null, Rect(left, top, left + w, top + h), null)
    return canvasBitmap
  }

  private fun encodeWebP(bitmap: Bitmap, quality: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val format = if (android.os.Build.VERSION.SDK_INT >= 30) {
      Bitmap.CompressFormat.WEBP_LOSSY
    } else {
      @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
    }
    bitmap.compress(format, quality, out)
    return out.toByteArray()
  }

  /** Wrap static WebP frames (VP8/VP8L chunks) into an animated WebP. */
  private fun muxAnimatedWebP(
    frames: List<ByteArray>, width: Int, height: Int, frameDurationMs: Int
  ): ByteArray {
    fun chunk(tag: String, payload: ByteArray): ByteArray {
      val out = ByteArrayOutputStream()
      out.write(tag.toByteArray(Charsets.US_ASCII))
      out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(payload.size).array())
      out.write(payload)
      if (payload.size % 2 == 1) out.write(0)
      return out.toByteArray()
    }
    fun frameChunk(webp: ByteArray): ByteArray {
      // RIFF header is 12 bytes; first chunk tag+size follows.
      val tag = String(webp, 12, 4, Charsets.US_ASCII)
      val size = ByteBuffer.wrap(webp, 16, 4).order(ByteOrder.LITTLE_ENDIAN).int
      require(tag == "VP8 " || tag == "VP8L") { "Unsupported WebP frame $tag" }
      return webp.copyOfRange(12, 20 + size + (size % 2))
    }
    val body = ByteArrayOutputStream()
    body.write("WEBP".toByteArray(Charsets.US_ASCII))
    // VP8X: animation + alpha flags, canvas size-1 (24-bit LE each).
    val vp8x = ByteArray(10)
    vp8x[0] = 0x12 // alpha (0x10) | animation (0x02)
    fun put24(offset: Int, value: Int) {
      vp8x[offset] = (value and 0xFF).toByte()
      vp8x[offset + 1] = ((value shr 8) and 0xFF).toByte()
      vp8x[offset + 2] = ((value shr 16) and 0xFF).toByte()
    }
    put24(4, width - 1); put24(7, height - 1)
    body.write(chunk("VP8X", vp8x))
    // ANIM: background color (BGRA) + loop count 0 = forever.
    body.write(chunk("ANIM", ByteArray(6)))
    for (frame in frames) {
      val anmf = ByteArrayOutputStream()
      val header = ByteArray(16)
      fun put24h(offset: Int, value: Int) {
        header[offset] = (value and 0xFF).toByte()
        header[offset + 1] = ((value shr 8) and 0xFF).toByte()
        header[offset + 2] = ((value shr 16) and 0xFF).toByte()
      }
      put24h(0, 0); put24h(3, 0) // x, y (in 2px units)
      put24h(6, width - 1); put24h(9, height - 1)
      put24h(12, frameDurationMs)
      header[15] = 0 // dispose/blend flags
      anmf.write(header)
      anmf.write(frameChunk(frame))
      body.write(chunk("ANMF", anmf.toByteArray()))
    }
    val bodyBytes = body.toByteArray()
    val out = ByteArrayOutputStream()
    out.write("RIFF".toByteArray(Charsets.US_ASCII))
    out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(bodyBytes.size).array())
    out.write(bodyBytes)
    return out.toByteArray()
  }
}

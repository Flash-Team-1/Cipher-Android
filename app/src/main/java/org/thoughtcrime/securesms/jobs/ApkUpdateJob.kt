package org.thoughtcrime.securesms.jobs

import android.app.DownloadManager
import android.os.Build
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.fasterxml.jackson.annotation.JsonProperty
import okhttp3.Request
import org.signal.core.util.Hex
import org.signal.core.util.JsonUtils
import org.signal.core.util.forEach
import org.signal.core.util.getDownloadManager
import org.signal.core.util.logging.Log
import org.signal.core.util.requireInt
import org.signal.core.util.requireLong
import org.signal.core.util.requireString
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.apkupdate.ApkUpdateDownloadManagerReceiver
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.impl.NetworkConstraint
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.supabase.CipherBackend
import kotlinx.coroutines.runBlocking
import org.thoughtcrime.securesms.util.Environment
import org.thoughtcrime.securesms.util.FileUtils
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest

/**
 * Designed to be a periodic job that checks for new app updates when the user is running a build that
 * is distributed outside of the play store (like our website build).
 *
 * It uses the DownloadManager to actually download the APK for some easy reliability, considering the
 * file it's downloading it rather large (70+ MB).
 */
class ApkUpdateJob private constructor(parameters: Parameters) : BaseJob(parameters) {

  companion object {
    const val KEY = "UpdateApkJob"
    private val TAG = Log.tag(ApkUpdateJob::class.java)
  }

  constructor() : this(
    Parameters.Builder()
      .setQueue(KEY)
      .setMaxInstancesForFactory(2)
      .addConstraint(NetworkConstraint.KEY)
      .setMaxAttempts(2)
      .build()
  )

  override fun serialize(): ByteArray? = null

  override fun getFactoryKey(): String = KEY

  @Throws(IOException::class)
  public override fun onRun() {
    if (!BuildConfig.MANAGES_APP_UPDATES) {
      Log.w(TAG, "Not an app-updating build! Exiting.")
      return
    }

    // Update channel: admin-accepted beta subscribers check the beta
    // manifest (Cipher-Updates/beta.json) in addition to stable;
    // pending/rejected/removed and everyone else only ever fetch the
    // stable manifest. Refresh the server status first so an admin
    // removal / leaving beta on another device takes effect
    // before any beta download; offline or pre-migration falls back to
    // the cached state, which defaults to stable.
    runCatching { runBlocking { CipherBackend.refreshBetaStatus(context) } }
    val betaAccepted = CipherBackend.cachedBetaOptedIn(context)
    val stableManifestUrl: String? = BuildConfig.APK_UPDATE_MANIFEST_URL
    val betaManifestUrl: String? = BuildConfig.APK_UPDATE_BETA_MANIFEST_URL
    Log.d(TAG, "Checking for APK update (channel: ${if (betaAccepted) "beta" else "stable"})")

    val stableDescriptor = stableManifestUrl?.let { fetchUpdateDescriptor(it) }
    val betaDescriptor = if (betaAccepted && betaManifestUrl != null) {
      fetchUpdateDescriptor(betaManifestUrl)
    } else {
      null
    }
    // Beta users get whichever channel is newer, so a stable release that
    // overtakes the last beta still reaches them; beta wins ties.
    val updateDescriptor: UpdateDescriptor = listOfNotNull(betaDescriptor, stableDescriptor)
      .maxWithOrNull(compareBy<UpdateDescriptor> { it.versionCode }
        .thenBy { if (it === betaDescriptor) 1 else 0 })
      ?: run {
        // No manifest published yet on the applicable channel(s): a
        // successful check with nothing to do, never a crash.
        Log.i(TAG, "No Cipher update manifest published yet")
        SignalStore.apkUpdate.lastSuccessfulCheck = System.currentTimeMillis()
        return
      }

    // ABI split selection: download only this device's split (arm64-v8a
    // primary) instead of the universal APK; fall back to the default url.
    val selectedAbi = Build.SUPPORTED_ABIS.firstOrNull { abi ->
      updateDescriptor.abiUrls?.containsKey(abi) == true &&
        updateDescriptor.abiDigests?.containsKey(abi) == true
    }
    val effectiveUrl = selectedAbi?.let { updateDescriptor.abiUrls?.get(it) } ?: updateDescriptor.url
    val effectiveDigest = selectedAbi?.let { updateDescriptor.abiDigests?.get(it) } ?: updateDescriptor.digest
    if (updateDescriptor.versionCode <= 0 || updateDescriptor.versionName == null || effectiveUrl == null || effectiveDigest == null) {
      Log.w(TAG, "Invalid update descriptor! $updateDescriptor")
      return
    } else {
      Log.d(TAG, "Got descriptor: $updateDescriptor")
    }

    if (shouldUpdate(getCurrentAppVersionCode(), updateDescriptor, SignalStore.apkUpdate.lastApkUploadTime, Environment.IS_WEBSITE)) {
      Log.i(TAG, "Newer version code available. Current: (versionCode: ${getCurrentAppVersionCode()}, uploadTime: ${SignalStore.apkUpdate.lastApkUploadTime}), Update: (versionCode: ${updateDescriptor.versionCode}, uploadTime: ${updateDescriptor.uploadTimestamp})")
      val digest: ByteArray = Hex.fromStringCondensed(effectiveDigest)
      val downloadStatus: DownloadStatus = getDownloadStatus(effectiveUrl, digest)

      Log.i(TAG, "Download status: ${downloadStatus.status}")

      if (downloadStatus.status == DownloadStatus.Status.COMPLETE) {
        Log.i(TAG, "Download status complete, notifying...")
        handleDownloadComplete(downloadStatus.downloadId)
      } else if (downloadStatus.status == DownloadStatus.Status.MISSING) {
        Log.i(TAG, "Download status missing, starting download...")
        handleDownloadStart(effectiveUrl, updateDescriptor.versionName, digest, updateDescriptor.uploadTimestamp ?: 0)
      }
    } else {
      Log.d(TAG, "Version code is the same or older than our own. Current: (versionCode: ${getCurrentAppVersionCode()}, uploadTime: ${SignalStore.apkUpdate.lastApkUploadTime}), Update: (versionCode: ${updateDescriptor.versionCode}, uploadTime: ${updateDescriptor.uploadTimestamp})")
    }

    SignalStore.apkUpdate.lastSuccessfulCheck = System.currentTimeMillis()
  }

  public override fun onShouldRetry(e: Exception): Boolean {
    return e is IOException
  }

  override fun onFailure() {
    Log.w(TAG, "Update check failed")
  }

  @Throws(PackageManager.NameNotFoundException::class)
  private fun getCurrentAppVersionCode(): Int {
    val packageManager = context.packageManager
    val packageInfo = packageManager.getPackageInfo(context.packageName, 0)
    return packageInfo.versionCode
  }

  private fun getDownloadStatus(uri: String, remoteDigest: ByteArray): DownloadStatus {
    val pendingDownloadId: Long = SignalStore.apkUpdate.downloadId
    val pendingDigest: ByteArray? = SignalStore.apkUpdate.digest

    if (pendingDownloadId == -1L || pendingDigest == null || !MessageDigest.isEqual(pendingDigest, remoteDigest)) {
      SignalStore.apkUpdate.clearDownloadAttributes()
      return DownloadStatus(DownloadStatus.Status.MISSING, -1)
    }

    val query = DownloadManager.Query().apply {
      setFilterByStatus(DownloadManager.STATUS_PAUSED or DownloadManager.STATUS_PENDING or DownloadManager.STATUS_RUNNING or DownloadManager.STATUS_SUCCESSFUL)
      setFilterById(pendingDownloadId)
    }

    context.getDownloadManager().query(query).forEach { cursor ->
      val jobStatus = cursor.requireInt(DownloadManager.COLUMN_STATUS)
      val jobRemoteUri = cursor.requireString(DownloadManager.COLUMN_URI)
      val downloadId = cursor.requireLong(DownloadManager.COLUMN_ID)

      if (jobRemoteUri == uri && downloadId == pendingDownloadId) {
        return if (jobStatus == DownloadManager.STATUS_SUCCESSFUL) {
          val digest = getDigestForDownloadId(downloadId)
          if (digest != null && MessageDigest.isEqual(digest, remoteDigest)) {
            DownloadStatus(DownloadStatus.Status.COMPLETE, downloadId)
          } else {
            Log.w(TAG, "Found downloadId $downloadId, but the digest doesn't match! Considering it missing.")
            SignalStore.apkUpdate.clearDownloadAttributes()
            DownloadStatus(DownloadStatus.Status.MISSING, downloadId)
          }
        } else {
          DownloadStatus(DownloadStatus.Status.PENDING, downloadId)
        }
      }
    }

    return DownloadStatus(DownloadStatus.Status.MISSING, -1)
  }

  private fun handleDownloadStart(uri: String?, versionName: String?, digest: ByteArray, uploadTimestamp: Long) {
    deleteExistingDownloadedApks(context)

    val downloadRequest = DownloadManager.Request(Uri.parse(uri)).apply {
      setAllowedNetworkTypes(DownloadManager.Request.NETWORK_WIFI)
      setTitle("Downloading Cipher update")
      setDescription("Downloading Cipher $versionName")
      setDestinationInExternalFilesDir(context, null, "signal-update.apk")
      setNotificationVisibility(DownloadManager.Request.VISIBILITY_HIDDEN)
    }

    val downloadId = context.getDownloadManager().enqueue(downloadRequest)
    // DownloadManager will trigger [UpdateApkReadyListener] when finished via a broadcast

    SignalStore.apkUpdate.setDownloadAttributes(downloadId, digest, uploadTimestamp)
  }

  private fun handleDownloadComplete(downloadId: Long) {
    val intent = Intent(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
    intent.putExtra(DownloadManager.EXTRA_DOWNLOAD_ID, downloadId)
    ApkUpdateDownloadManagerReceiver().onReceive(context, intent)
  }

  private fun getDigestForDownloadId(downloadId: Long): ByteArray? {
    return try {
      FileInputStream(context.getDownloadManager().openDownloadedFile(downloadId).fileDescriptor).use { stream ->
        FileUtils.getFileDigest(stream)
      }
    } catch (e: IOException) {
      Log.w(TAG, "Failed to get digest for downloadId! $downloadId", e)
      null
    }
  }

  private fun deleteExistingDownloadedApks(context: Context) {
    val directory = context.getExternalFilesDir(null)
    if (directory == null) {
      Log.w(TAG, "Failed to read external files directory.")
      return
    }

    for (file in directory.listFiles() ?: emptyArray()) {
      if (file.name.startsWith("signal-update")) {
        if (file.delete()) {
          Log.d(TAG, "Deleted " + file.name)
        }
      }
    }
  }

  /** Fetch and parse one channel manifest. 404 / invalid JSON mean
   *  "nothing published on this channel" (null), not a failed check;
   *  other HTTP/network failures throw so the job retries. */
  private fun fetchUpdateDescriptor(manifestUrl: String): UpdateDescriptor? {
    val request = Request.Builder().url(manifestUrl).build()
    val raw: String = AppDependencies.okHttpClient.newCall(request).execute().use { response ->
      if (response.code == 404) return null
      if (!response.isSuccessful || response.body == null) {
        throw IOException("Failed to read update descriptor")
      }
      response.body!!.string()
    }
    return try {
      JsonUtils.fromJson(raw, UpdateDescriptor::class.java)
    } catch (e: Exception) {
      Log.w(TAG, "Invalid Cipher update manifest at $manifestUrl", e)
      null
    }
  }

  private fun shouldUpdate(currentVersionCode: Int, updateDescriptor: UpdateDescriptor, lastApkUploadTime: Long, isWebsite: Boolean): Boolean {
    return if (isWebsite) {
      return updateDescriptor.versionCode > currentVersionCode
    } else {
      return updateDescriptor.versionCode > currentVersionCode || (updateDescriptor.versionCode == currentVersionCode && (updateDescriptor.uploadTimestamp ?: 0) > lastApkUploadTime)
    }
  }

  private data class UpdateDescriptor(
    @JsonProperty
    val versionCode: Int = 0,

    @JsonProperty
    val versionName: String? = null,

    @JsonProperty
    val url: String? = null,

    @JsonProperty("sha256sum")
    val digest: String? = null,

    @JsonProperty
    val uploadTimestamp: Long? = null,

    @JsonProperty("abiUrls")
    val abiUrls: Map<String, String>? = null,

    @JsonProperty("abiSha256sums")
    val abiDigests: Map<String, String>? = null,

    /** Optional publishing marker: "beta" in beta.json, "stable" (or
     *  absent) in latest.json. Logged only; the channel is decided by
     *  which manifest was fetched, never by trusting this field. */
    @JsonProperty
    val channel: String? = null
  )

  private class DownloadStatus(val status: Status, val downloadId: Long) {
    enum class Status {
      PENDING,
      COMPLETE,
      MISSING
    }
  }

  class Factory : Job.Factory<ApkUpdateJob?> {
    override fun create(parameters: Parameters, serializedData: ByteArray?): ApkUpdateJob {
      return ApkUpdateJob(parameters)
    }
  }
}

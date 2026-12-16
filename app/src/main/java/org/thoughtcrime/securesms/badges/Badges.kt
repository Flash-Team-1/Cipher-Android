package org.thoughtcrime.securesms.badges

import android.net.Uri
import org.signal.core.models.badges.Badge
import org.signal.core.models.badges.Badge.Category.Companion.fromCode
import org.signal.core.util.ScreenDensity
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.database.model.databaseprotos.BadgeList
import org.whispersystems.signalservice.api.profiles.SignalServiceProfile
import java.math.BigDecimal
import java.sql.Timestamp
import java.util.concurrent.TimeUnit

object Badges {

  private val TAG: String = Log.tag(Badges::class.java)

  private fun getBadgeImageUri(densityPath: String): Uri {
    return Uri.parse(BuildConfig.BADGE_STATIC_ROOT).buildUpon()
      .appendPath(densityPath)
      .build()
  }

  private fun getBestBadgeImageUriForDevice(serviceBadge: SignalServiceProfile.Badge): Pair<Uri, String> {
    return when (ScreenDensity.getBestDensityBucketForDevice()) {
      "ldpi" -> Pair(getBadgeImageUri(serviceBadge.sprites6[0]), "ldpi")
      "mdpi" -> Pair(getBadgeImageUri(serviceBadge.sprites6[1]), "mdpi")
      "hdpi" -> Pair(getBadgeImageUri(serviceBadge.sprites6[2]), "hdpi")
      "xxhdpi" -> Pair(getBadgeImageUri(serviceBadge.sprites6[4]), "xxhdpi")
      "xxxhdpi" -> Pair(getBadgeImageUri(serviceBadge.sprites6[5]), "xxxhdpi")
      else -> Pair(getBadgeImageUri(serviceBadge.sprites6[3]), "xhdpi")
    }.also {
      Log.d(TAG, "Selected badge density ${it.second}")
    }
  }

  private fun getTimestamp(bigDecimal: BigDecimal): Long {
    return Timestamp(bigDecimal.toLong() * 1000).time
  }

  @JvmStatic
  fun fromDatabaseBadge(badge: BadgeList.Badge): Badge {
    return Badge(
      badge.id,
      fromCode(badge.category),
      badge.name.replace("Signal", "Cipher"),
      badge.description.replace("Signal", "Cipher"),
      Uri.parse(badge.imageUrl),
      badge.imageDensity,
      badge.expiration,
      badge.visible,
      0L
    )
  }

  @JvmStatic
  fun toDatabaseBadge(badge: Badge): BadgeList.Badge {
    return BadgeList.Badge(
      id = badge.id,
      category = badge.category.code,
      description = badge.description,
      expiration = badge.expirationTimestamp,
      visible = badge.visible,
      name = badge.name,
      imageUrl = badge.imageUrl.toString(),
      imageDensity = badge.imageDensity
    )
  }

  @JvmStatic
  fun fromServiceBadge(serviceBadge: SignalServiceProfile.Badge): Badge {
    val uriAndDensity: Pair<Uri, String> = getBestBadgeImageUriForDevice(serviceBadge)
    return Badge(
      serviceBadge.id,
      fromCode(serviceBadge.category),
      serviceBadge.name.replace("Signal", "Cipher"),
      serviceBadge.description.replace("Signal", "Cipher"),
      uriAndDensity.first,
      uriAndDensity.second,
      serviceBadge.expiration?.let { getTimestamp(it) } ?: 0,
      serviceBadge.visible,
      TimeUnit.SECONDS.toMillis(serviceBadge.duration)
    )
  }

  // Exact original supporter-badge sprite sheets (Boost/Star/Planet/Sun),
  // in ldpi/mdpi/hdpi/xhdpi/xxhdpi/xxxhdpi order. The original
  // BadgeSpriteTransformation cuts the full circular artwork (light and
  // dark frames) out of these sheets, exactly as the original app does.
  private val cipherSupporterSprites: Map<String, List<String>> = mapOf(
    "boost" to listOf("9f6c55b8b0d38cb10fafd6af70e57bb321c5db04c7ce0a2ee3dbb257d64b15d0.png", "2259dc6eba1054d8f681ff72d3de552b5113a4bfe2019406c4aa99956077a8eb.png", "4f46957049ee1b0caa1c67c1d26a14850abdb6a91da318d0bf1920480ca15769.png", "83220e85bd0b05d87a684cd706b6ea4d49feead653ad891966b673461f86f484.png", "b75cc65b5311abd3a0ffcc0ed9f6eb3edaf48dae91d1ff0063ad9b124b5b7780.png", "f1a2086f6cbd303f65df1a6250ccc7dd075c9ba3fa5a0f9d226f5357b11939fd.png"),
    "star" to listOf("bd21c73260e19bde0ee9cc3c9a11bb8736e974fb246a89c3c389513c9c4a1dee.png", "07d7046d6d05d6c9578aa9aaccd8d31667f103b599c94ba3669a410148d78004.png", "fcdb962bb49a30d33441f7950616cdbc138974aa4275957f4d0b6f44995db048.png", "bc02c99f07674adadd6c1446959f8b56c3ec17aa0c1d115a3367d5b20cc337df.png", "13a53c662f6921064a809f39b81a514dcf2b8e155738126213de8e5152f97e88.png", "65cd037861909df8e2f72cfe43e61b85e5d47078c722ab9e547ba7b221ddaefd.png"),
    "planet" to listOf("b478b78dec78efa3133ba8b91d936c763ad3c7f45ef63eff04aa0069b7d32303.png", "302d1e8eee2a807d66ebc41fdffaa7e5e5092c4a48a4bf354ae0e0f2f913f980.png", "97a87068c7269856d517ab306ac14293020497b32144d8e06e4c21c6c135a484.png", "e7e90e3bc088b134057b044134f3ccb0d60e1e95f1a507dd43eb3af96359bb33.png", "b25b1f3f58a43c8871e5e946c607a8bccbc64deef226d658293e571d9ee0062e.png", "6014c26d3c17191f31ed73adcdc46ee3ecfbf505318324cde6a69567a315dc45.png"),
    "sun" to listOf("7a99ad1d982329e2454ee8fad17e7bc5fab165325026cf048200228c300b6a5c.png", "0408226e97ea73aa1846fcace694acf16e13cf6d1bfb36afb559d5d1c0d19aaa.png", "dd90f8d2d497232462b2d65b3d1f24c2d43a00068ebed65cea765fa4ed373270.png", "23a03150b55b3996b82ba2c046b38d532df154bc9c3f4b6a3a63a9e17ed62cb5.png", "1b41774fda53115aaabdd3523a91daf08fe4b25e26dbf3e106c6e58a43de6559.png", "f95bdb7f9a783f3035df4d1845447eff62dad7c1d746350fd2659e80b8b96562.png")
  )

  private fun cipherSpriteUriAndDensity(key: String): Pair<Uri, String>? {
    val sprites = cipherSupporterSprites[key] ?: return null
    return when (ScreenDensity.getBestDensityBucketForDevice()) {
      "ldpi" -> Pair(getBadgeImageUri(sprites[0]), "ldpi")
      "mdpi" -> Pair(getBadgeImageUri(sprites[1]), "mdpi")
      "hdpi" -> Pair(getBadgeImageUri(sprites[2]), "hdpi")
      "xxhdpi" -> Pair(getBadgeImageUri(sprites[4]), "xxhdpi")
      "xxxhdpi" -> Pair(getBadgeImageUri(sprites[5]), "xxxhdpi")
      else -> Pair(getBadgeImageUri(sprites[3]), "xhdpi")
    }
  }

  /** Builds a Cipher supporter badge backed by the exact original artwork. */
  @JvmStatic
  fun cipherSupporterBadge(
    key: String,
    name: String,
    description: String,
    expirationTimestamp: Long,
    visible: Boolean
  ): Badge {
    val uriAndDensity = cipherSpriteUriAndDensity(key)
    return Badge(
      id = "CIPHER_" + key.uppercase(),
      category = Badge.Category.Donor,
      name = name,
      description = description,
      imageUrl = uriAndDensity?.first ?: Uri.EMPTY,
      imageDensity = uriAndDensity?.second ?: "xhdpi",
      expirationTimestamp = expirationTimestamp,
      visible = visible,
      duration = 0L
    )
  }

  /**
   * Re-points a stored Cipher supporter badge at the exact original sprite
   * sheet for this device's density, so badges saved by older builds (which
   * referenced substitute local drawables) render the full original circular
   * artwork everywhere without waiting for a re-sync.
   */
  @JvmStatic
  fun resolveCipherBadge(badge: Badge): Badge {
    if (!badge.id.startsWith("CIPHER_")) return badge
    val key = badge.id.removePrefix("CIPHER_").lowercase()
    val uriAndDensity = cipherSpriteUriAndDensity(key) ?: return badge
    return badge.copy(imageUrl = uriAndDensity.first, imageDensity = uriAndDensity.second)
  }
}

/*
 * Copyright 2024 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.glide.cache

import com.bumptech.glide.load.Options
import com.bumptech.glide.load.ResourceDecoder
import com.bumptech.glide.load.engine.Resource
import org.signal.apng.ApngDecoder
import org.signal.glide.apng.ApngOptions
import org.signal.glide.common.io.InputStreamFactory
import java.io.IOException

class ApngInputStreamFactoryResourceDecoder : ResourceDecoder<InputStreamFactory, ApngDecoder> {

  override fun handles(source: InputStreamFactory, options: Options): Boolean {
    if (options.get(ApngOptions.ANIMATE) != true) {
      return false
    }
    return try {
      source.create().use { ApngDecoder.isApng(it) }
    } catch (e: Exception) {
      // Missing/replaced/corrupt file: let the bitmap decoder render the
      // static frame or placeholder instead of crashing the load.
      false
    }
  }

  @Throws(IOException::class)
  override fun decode(source: InputStreamFactory, width: Int, height: Int, options: Options): Resource<ApngDecoder>? {
    val decoder = try {
      ApngDecoder.create(contentLength = source.length()) { source.create() }
    } catch (e: IOException) {
      throw e
    } catch (e: Exception) {
      throw IOException("Failed to create APNG decoder", e)
    }
    return ApngResource(decoder)
  }
}

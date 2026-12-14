package org.thoughtcrime.securesms.supabase

import org.thoughtcrime.securesms.keyvalue.SignalStore

/**
 * Cipher accounts are provisioned locally (ACI = Supabase user id, no E164,
 * no Signal service password) so the real main UI opens. They must never
 * talk to Signal's servers: no auth websocket, no registered-constraint
 * jobs, no Signal-service banners/megaphones.
 */
object CipherMode {
  @JvmStatic
  fun isCipherAccount(): Boolean =
    SignalStore.account.isRegistered &&
      SignalStore.account.aci != null &&
      SignalStore.account.e164 == null
}

package dev.mandel.layer.pass

import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.vault.VaultController

/**
 * What the screens show and do. [MainActivity] is the real one; debug builds
 * have a preview with sample entries and no vault (PassPreviewActivity).
 */
interface PassHost {
    val access: VaultController
    val snapshot: Vault.Snapshot?
    val refreshing: Boolean get() = false
    val loadError: String?
    val unlocked: Boolean
    val memory: PassMemory
    val syncStatus: LayerClient.SyncStatus?
    var screen: MainActivity.Screen
    var message: String?
    var undo: Entry?

    fun lock()
    fun refresh()
    fun revoke(w: Wrap)
    fun reveal(e: Entry)
    fun save(existing: Entry?, path: String, url: String, text: String)
    fun delete(e: Entry)
    fun restore(e: Entry)
    fun addSamples()
    fun wipe()
    fun openTrash()
    fun copy(label: String, value: String)
}

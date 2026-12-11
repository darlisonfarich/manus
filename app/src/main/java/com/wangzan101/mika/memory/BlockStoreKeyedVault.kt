package com.wangzan101.mika.memory

import android.content.Context
import com.google.android.gms.auth.blockstore.Blockstore
import com.google.android.gms.auth.blockstore.BlockstoreClient
import com.google.android.gms.auth.blockstore.DeleteBytesRequest
import com.google.android.gms.auth.blockstore.RetrieveBytesRequest
import com.google.android.gms.auth.blockstore.StoreBytesData
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.TimeUnit

/**
 * Build 69: Mika's memory copy in the Block Store, beside the link's rescue copy (gadget/BlockStoreVault): on the
 * device, encrypted by the system, tied to the app, never sent to the cloud. Off the main thread only.
 */
internal class BlockStoreKeyedVault(context: Context) : KeyedVault {
    private val client = Blockstore.getClient(context.applicationContext)

    override val maxBytes: Int = BlockstoreClient.MAX_SIZE

    override fun read(keys: List<String>, timeoutMs: Long): Map<String, ByteArray> {
        val request = RetrieveBytesRequest.Builder().setKeys(keys).build()
        val response = Tasks.await(client.retrieveBytes(request), timeoutMs, TimeUnit.MILLISECONDS)
        return response.blockstoreDataMap.mapValues { it.value.bytes }
    }

    override fun write(key: String, bytes: ByteArray) {
        val data = StoreBytesData.Builder().setKey(key).setBytes(bytes).setShouldBackupToCloud(false).build()
        Tasks.await(client.storeBytes(data), WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    override fun delete(keys: List<String>) {
        val request = DeleteBytesRequest.Builder().setKeys(keys).build()
        Tasks.await(client.deleteBytes(request), WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private companion object {
        const val WRITE_TIMEOUT_MS = 10_000L
    }
}

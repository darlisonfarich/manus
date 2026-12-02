package com.wangzan101.mika.gadget

import android.content.Context
import com.google.android.gms.auth.blockstore.Blockstore
import com.google.android.gms.auth.blockstore.BlockstoreClient
import com.google.android.gms.auth.blockstore.DeleteBytesRequest
import com.google.android.gms.auth.blockstore.RetrieveBytesRequest
import com.google.android.gms.auth.blockstore.StoreBytesData
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.TimeUnit

/**
 * A cópia de resgate na Block Store do Google Play services: fica no aparelho (sem nuvem), cifrada pelo sistema e
 * presa ao app; relatos de quem usa dizem que sobrevive a desinstalar e reinstalar no mesmo aparelho (a documentação
 * oficial fala do aparelho novo, não da reinstalação: conferir no aparelho). Sem Google Play services as chamadas
 * falham e o [PairingRescue] trata como "indisponível". Só roda fora da thread principal.
 */
internal class BlockStoreVault(context: Context) : RescueVault {
    private val client = Blockstore.getClient(context.applicationContext)

    override val maxBytes: Int = BlockstoreClient.MAX_SIZE

    override fun read(timeoutMs: Long): ByteArray? {
        val request = RetrieveBytesRequest.Builder().setKeys(listOf(KEY)).build()
        val response = Tasks.await(client.retrieveBytes(request), timeoutMs, TimeUnit.MILLISECONDS)
        return response.blockstoreDataMap[KEY]?.bytes
    }

    override fun write(bytes: ByteArray) {
        val data = StoreBytesData.Builder().setKey(KEY).setBytes(bytes).setShouldBackupToCloud(false).build()
        Tasks.await(client.storeBytes(data), WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    override fun clear() {
        val request = DeleteBytesRequest.Builder().setKeys(listOf(KEY)).build()
        Tasks.await(client.deleteBytes(request), WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private companion object {
        const val KEY = "muse_manus_gadget_link_v1"
        const val WRITE_TIMEOUT_MS = 10_000L
    }
}

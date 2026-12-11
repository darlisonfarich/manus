package com.wangzan101.mika.memory

import com.wangzan101.mika.core.memory.MemoryItem
import com.wangzan101.mika.core.memory.MemoryKind
import com.wangzan101.mika.core.memory.MemoryPersistence
import com.wangzan101.mika.core.memory.MemorySource
import com.wangzan101.mika.core.memory.MemoryStatus
import com.wangzan101.mika.core.memory.ProfileBackend
import com.wangzan101.mika.core.memory.ProfileEntry
import com.wangzan101.mika.core.memory.ProfileStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executor

class MemoryRescueTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Block Store stand-in: one map that outlives the "install" (each test builds new files and a new rescue on it). */
    private class FakeVault(override val maxBytes: Int = 128) : KeyedVault {
        val entries = linkedMapOf<String, ByteArray>()
        var failReads = false
        override fun read(keys: List<String>, timeoutMs: Long): Map<String, ByteArray> {
            if (failReads) throw IllegalStateException("no play services")
            return keys.mapNotNull { k -> entries[k]?.let { k to it.copyOf() } }.toMap()
        }
        override fun write(key: String, bytes: ByteArray) { require(bytes.size <= maxBytes); entries[key] = bytes.copyOf() }
        override fun delete(keys: List<String>) { keys.forEach { entries.remove(it) } }
    }

    /** A plain file per list (the real ones are encrypted; what matters here is "exists or not"). */
    private class PlainMemory(val file: File) : MemoryPersistence {
        var items: List<MemoryItem> = emptyList()
        override fun load(): List<MemoryItem> = if (file.exists()) items else emptyList()
        override fun save(items: List<MemoryItem>) { file.parentFile.mkdirs(); file.writeText("x"); this.items = items }
    }

    private class PlainProfile(val file: File) : ProfileBackend {
        var entries: List<ProfileEntry> = emptyList()
        override fun read(): List<ProfileEntry> = if (file.exists()) entries else emptyList()
        override fun write(entries: List<ProfileEntry>) { file.parentFile.mkdirs(); file.writeText("x"); this.entries = entries }
    }

    private val inline = Executor { it.run() }

    private fun gen(vault: FakeVault) = vault.entries.getValue(MemoryRescue.META).toString(Charsets.UTF_8).split(';')[3].toInt()
    private val logs = mutableListOf<String>()

    private inner class Install(val vault: FakeVault, dir: File = tmp.newFolder()) {
        val memFile = File(dir, "memory/memory.bin")
        val profFile = File(dir, "memory/profile.bin")
        val memInner = PlainMemory(memFile)
        val profInner = PlainProfile(profFile)
        val rescue = MemoryRescue(
            vault = { vault },
            localMemory = { memInner.load() },
            localProfile = { profInner.read() },
            memoryPresent = { memFile.exists() },
            profilePresent = { profFile.exists() },
            log = { logs += it },
            executor = inline,
        )
        val memory = RescuedMemoryPersistence(memInner, memFile, rescue)
        val profile = RescuedProfileBackend(profInner, profFile, rescue)
    }

    private fun item(id: String, text: String) = MemoryItem(
        id = id, kind = MemoryKind.preference, content = text, keywords = listOf("k$id"),
        source = MemorySource(type = "user_said", quote = text, conversationId = "c1", atMs = 5L),
        status = MemoryStatus.active, createdAt = 1L, updatedAt = 2L,
    )

    private val items = (1..12).map { item("$it", "Darlison prefere a opção $it, sem pressa, com detalhes que não comprimem bem: ${it * 7919}") }
    private val rows = listOf(
        ProfileEntry("p1", "Mora em Curitiba.", 1L, ProfileStatus.superseded, 2L),
        ProfileEntry("p2", "Prefere respostas em português.", 3L, ProfileStatus.active),
    )

    @Test fun aReinstallGetsBackTheMemoryAndTheProfileFromChunks() {
        val vault = FakeVault()
        val old = Install(vault)
        old.memory.save(items)
        old.profile.write(rows)
        val chunks = vault.entries.keys.count { it.startsWith(MemoryRescue.META + "_") }
        assertTrue("copy should span several 128-byte entries, got $chunks", chunks > 1)

        val fresh = Install(vault) // uninstall: files and process gone, vault stays
        assertEquals(items, fresh.memory.load())
        assertEquals(rows, fresh.profile.read())
        assertTrue(fresh.memFile.exists())
        assertTrue(fresh.profFile.exists())
    }

    @Test fun restoringOneSideFirstNeverEmptiesTheOtherInTheCopy() {
        val vault = FakeVault(maxBytes = 4096)
        val old = Install(vault)
        old.memory.save(items)
        old.profile.write(rows)

        val fresh = Install(vault)
        assertEquals(rows, fresh.profile.read())
        fresh.profile.write(rows + ProfileEntry("p3", "Tem um POCO.", 4L, ProfileStatus.active)) // mirrors before memory is read
        assertEquals(items, fresh.memory.load())

        val third = Install(vault)
        assertEquals(items, third.memory.load())
        assertEquals(3, third.profile.read().size)
    }

    @Test fun aMemoryTheOwnerClearedOnThisInstallNeverComesBack() {
        val vault = FakeVault(maxBytes = 4096)
        val inst = Install(vault)
        inst.memory.save(items)
        inst.profile.write(rows)
        inst.memory.save(emptyList()) // file exists, empty

        assertEquals(emptyList<MemoryItem>(), inst.memory.load())
        val fresh = Install(vault)
        assertEquals(emptyList<MemoryItem>(), fresh.memory.load())
        assertEquals(rows, fresh.profile.read())
    }

    @Test fun clearAllDeletesEveryEntryOfTheCopy() {
        val vault = FakeVault()
        val inst = Install(vault)
        inst.memory.save(items)
        inst.profile.write(rows)
        vault.entries["other_app_entry"] = byteArrayOf(1)

        inst.rescue.clear()
        assertEquals(setOf("other_app_entry"), vault.entries.keys)
        assertEquals(emptyList<MemoryItem>(), Install(vault).memory.load())
    }

    @Test fun aCopyThatCannotBeReadIsNeverOverwritten() {
        val vault = FakeVault(maxBytes = 4096)
        val old = Install(vault)
        old.memory.save(items)
        old.profile.write(rows)
        val before = vault.entries.mapValues { it.value.toList() }

        vault.failReads = true
        val fresh = Install(vault)
        assertEquals(emptyList<MemoryItem>(), fresh.memory.load())
        fresh.memory.save(listOf(item("new", "algo novo")))
        assertEquals(before, vault.entries.mapValues { it.value.toList() })
        assertTrue(logs.any { it.contains("mirror skipped") })

        vault.failReads = false
        assertEquals(items, Install(vault).memory.load()) // the next process still finds the old copy
    }

    @Test fun aDamagedCopyIsIgnored() {
        val vault = FakeVault()
        val old = Install(vault)
        old.memory.save(items)
        old.profile.write(rows)
        val key = MemoryRescue.chunkKey(gen(vault), 0)
        vault.entries[key] = vault.entries.getValue(key).also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }

        val fresh = Install(vault)
        assertNull(fresh.rescue.fetch())
        assertEquals(emptyList<MemoryItem>(), fresh.memory.load())
        assertTrue(logs.any { it.contains("damaged copy ignored") })
    }

    @Test fun anIncompleteOrUnknownCopyIsIgnored() {
        val vault = FakeVault()
        val old = Install(vault)
        old.memory.save(items)
        old.profile.write(rows)
        vault.entries.remove(MemoryRescue.chunkKey(gen(vault), 1))
        assertNull(Install(vault).rescue.fetch())

        vault.entries[MemoryRescue.META] = "9;1;abc;0".toByteArray()
        assertNull(Install(vault).rescue.fetch())
        assertTrue(logs.any { it.contains("incomplete copy ignored") })
        assertTrue(logs.any { it.contains("unknown copy ignored") })
    }

    @Test fun aCopyTooLargeForTheVaultIsRefusedAndTheOldOneStays() {
        val vault = FakeVault(maxBytes = 4096)
        val inst = Install(vault)
        inst.memory.save(items)
        inst.profile.write(rows)
        val before = vault.entries.mapValues { it.value.toList() }

        val noise = (1..4000).map { i -> item("big$i", (1..40).joinToString("") { j -> ((i * 31 + j * 17) % 9973).toString(36) }) }
        inst.memory.save(noise)
        assertEquals(before, vault.entries.mapValues { it.value.toList() })
        assertTrue(logs.any { it.contains("too_large") })
    }

    @Test fun anUnchangedCopyIsNotWrittenAgainAndStaleChunksGo() {
        val vault = object : KeyedVault {
            val inner = FakeVault()
            var writes = 0
            override val maxBytes get() = inner.maxBytes
            override fun read(keys: List<String>, timeoutMs: Long) = inner.read(keys, timeoutMs)
            override fun write(key: String, bytes: ByteArray) { writes++; inner.write(key, bytes) }
            override fun delete(keys: List<String>) = inner.delete(keys)
        }
        val dir = tmp.newFolder()
        val memFile = File(dir, "memory/memory.bin")
        val profFile = File(dir, "memory/profile.bin")
        val memInner = PlainMemory(memFile)
        val profInner = PlainProfile(profFile)
        val rescue = MemoryRescue({ vault }, { memInner.load() }, { profInner.read() }, { memFile.exists() }, { profFile.exists() }, { logs += it }, executor = inline)
        val memory = RescuedMemoryPersistence(memInner, memFile, rescue)
        RescuedProfileBackend(profInner, profFile, rescue).write(rows)
        memory.save(items)
        val afterSave = vault.writes
        memory.load()
        memory.load()
        assertEquals(afterSave, vault.writes)

        memory.save(items.take(1))
        val left = vault.inner.entries.keys.filter { it.startsWith(MemoryRescue.META + "_") }
        val meta = vault.inner.entries.getValue(MemoryRescue.META).toString(Charsets.UTF_8).split(';')
        assertEquals(meta[1].toInt(), left.size)
        assertFalse(left.contains(MemoryRescue.chunkKey(meta[3].toInt(), meta[1].toInt())))
    }

    @Test fun aFirstReadFromTheMainThreadStillFindsTheCopy() {
        val vault = FakeVault(maxBytes = 4096)
        val old = Install(vault)
        old.memory.save(items)
        old.profile.write(rows)
        val caller = Thread.currentThread()
        val readers = mutableListOf<Thread>()
        val watched = object : KeyedVault by vault {
            override fun read(keys: List<String>, timeoutMs: Long): Map<String, ByteArray> {
                readers += Thread.currentThread()
                return vault.read(keys, timeoutMs)
            }
        }
        val rescue = MemoryRescue({ watched }, { null }, { null }, onMainThread = { true }, executor = inline)
        assertEquals(items, rescue.fetch()?.memory)
        assertTrue(readers.isNotEmpty() && readers.none { it == caller })
    }

    @Test fun aWriteThatFailsHalfwayLeavesTheOldCopyWhole() {
        val vault = FakeVault()
        val inst = Install(vault)
        inst.memory.save(items)
        inst.profile.write(rows)

        var writes = 0
        val flaky = object : KeyedVault by vault {
            override fun write(key: String, bytes: ByteArray) {
                if (++writes == 2) throw IllegalStateException("store failed")
                vault.write(key, bytes)
            }
        }
        val dir = tmp.newFolder()
        val memFile = File(dir, "memory/memory.bin")
        val profFile = File(dir, "memory/profile.bin")
        val memInner = PlainMemory(memFile)
        val profInner = PlainProfile(profFile)
        val rescue = MemoryRescue({ flaky }, { memInner.load() }, { profInner.read() }, { memFile.exists() }, { profFile.exists() }, { logs += it }, executor = inline)
        assertEquals(items, RescuedMemoryPersistence(memInner, memFile, rescue).load())
        RescuedMemoryPersistence(memInner, memFile, rescue).save(items.take(3))
        assertTrue(logs.any { it.contains("write unavailable") })

        assertEquals(items, Install(vault).memory.load())
    }
}

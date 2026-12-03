package com.dashhome.tv.core.data.live

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.dashhome.tv.core.data.DashDatabase
import com.dashhome.tv.core.sources.m3u.M3uClient
import com.dashhome.tv.core.sources.xtream.XtreamClient
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveDaoTest {

    private lateinit var db: DashDatabase
    private lateinit var dao: LiveDao
    private lateinit var repo: LiveRepository

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, DashDatabase::class.java).allowMainThreadQueries().build()
        dao = db.liveDao()
        // Os clientes de rede não são usados aqui (só leitura/escrita no banco).
        repo = LiveRepository(dao, client = unusedXtream(), m3u = unusedM3u())
    }

    @After
    fun tearDown() = db.close()

    /** Publica uma lista: [perCategory] canais em cada categoria, ids = categoria*1000 + i. */
    private fun publish(vararg perCategory: Pair<String, Int>) = runBlocking {
        dao.clearStaging()
        var position = 0
        val categories = perCategory.mapIndexed { index, (cat, count) ->
            val rows = (1..count).map { i ->
                ChannelStagingEntity(
                    streamId = idOf(cat, i),
                    name = "$cat $i",
                    categoryId = cat,
                    iconUrl = null,
                    epgChannelId = null,
                    number = i,
                    position = position++,
                    hasArchive = false,
                )
            }
            dao.insertStaging(rows)
            CategoryEntity(cat, cat, index)
        }
        dao.publishStaging(categories)
    }

    private fun idOf(cat: String, i: Int): Long = (cat.hashCode().toLong() and 0xffff) * 100_000 + i

    @Test
    fun `paginas por chave cobrem a categoria inteira, em ordem e sem repetir`() = runBlocking {
        publish("A" to 450, "B" to 10)
        val seen = ArrayList<ChannelCard>()
        var after = -1
        while (true) {
            val page = repo.cardPage("A", after, 200)
            if (page.isEmpty()) break
            seen += page
            after = page.last().position
        }
        assertEquals(450, seen.size)
        assertEquals((1..450).map { "A $it" }, seen.map { it.name })
        assertEquals(seen.size, seen.map { it.streamId }.toSet().size)
    }

    @Test
    fun `countUpTo diz quantos canais vem ate o canal atual`() = runBlocking {
        publish("A" to 5, "B" to 300)
        val ch = dao.channel(idOf("B", 250))!!
        assertEquals(250, repo.countUpTo("B", ch.position))
    }

    @Test
    fun `favoritos na ordem em que foram marcados, e o cartao sabe que e favorito`() = runBlocking {
        publish("A" to 10)
        assertFalse(repo.hasFavorites())
        assertTrue(repo.toggleFavorite(idOf("A", 7), now = 1000))
        assertTrue(repo.toggleFavorite(idOf("A", 2), now = 1000)) // mesmo instante: continua depois
        assertTrue(repo.hasFavorites())
        assertEquals(listOf("A 7", "A 2"), repo.favoriteCards().map { it.name })
        assertTrue(repo.favoriteCards().all { it.favorite })
        val page = repo.cardPage("A", -1, 100)
        assertEquals(setOf("A 2", "A 7"), page.filter { it.favorite }.map { it.name }.toSet())

        assertFalse(repo.toggleFavorite(idOf("A", 7)))
        assertEquals(listOf("A 2"), repo.favoriteCards().map { it.name })
    }

    @Test
    fun `favorito sobrevive a atualizar a lista, some se o canal sumir e volta com ele`() = runBlocking {
        publish("A" to 10)
        repo.toggleFavorite(idOf("A", 9))
        publish("A" to 5) // canal 9 saiu da lista
        assertFalse(repo.hasFavorites())
        assertTrue(repo.favoriteCards().isEmpty())
        publish("A" to 10) // voltou
        assertEquals(listOf("A 9"), repo.favoriteCards().map { it.name })
    }

    @Test
    fun `trocar de lista apaga favoritos e recentes`() = runBlocking {
        publish("A" to 3)
        repo.toggleFavorite(idOf("A", 1))
        repo.markWatched(idOf("A", 2))
        repo.clear()
        publish("A" to 3)
        assertTrue(repo.favoriteCards().isEmpty())
        assertTrue(repo.recentCards().isEmpty())
    }

    @Test
    fun `recentes guardam so os 20 ultimos, do mais novo para o mais velho`() = runBlocking {
        publish("A" to 30)
        for (i in 1..30) repo.markWatched(idOf("A", i), now = i.toLong())
        repo.markWatched(idOf("A", 5), now = 100) // rever um antigo o traz para o topo
        val recents = repo.recentCards().map { it.name }
        assertEquals(LiveRepository.MAX_RECENTS, recents.size)
        assertEquals("A 5", recents.first())
        assertEquals("A 30", recents[1])
        assertFalse("A 1" in recents)
    }

    @Test
    fun `troca de canal entre favoritos da a volta nas pontas`() = runBlocking {
        publish("A" to 10)
        repo.toggleFavorite(idOf("A", 3), now = 1)
        repo.toggleFavorite(idOf("A", 8), now = 2)
        repo.toggleFavorite(idOf("A", 1), now = 3)
        val first = dao.channel(idOf("A", 3))!!
        val last = dao.channel(idOf("A", 1))!!
        assertEquals("A 8", repo.nextFavorite(first)?.name)
        assertEquals("A 3", repo.nextFavorite(last)?.name)
        assertEquals("A 1", repo.previousFavorite(first)?.name)
        // Canal que não é favorito: começa pelo primeiro (ou pelo último, para trás).
        val other = dao.channel(idOf("A", 5))!!
        assertEquals("A 3", repo.nextFavorite(other)?.name)
        assertEquals("A 1", repo.previousFavorite(other)?.name)
    }

    @Test
    fun `sem favoritos a troca entre favoritos nao acha nada`() = runBlocking {
        publish("A" to 3)
        assertNull(repo.nextFavorite(dao.channel(idOf("A", 1))!!))
    }

    @Test
    fun `migracao 3 para 4 mantem os canais e cria favoritos e recentes`() = runBlocking {
        val name = "migracao-teste.db"
        context.deleteDatabase(name)
        val file = context.getDatabasePath(name).also { it.parentFile?.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            V3_SCHEMA.forEach(old::execSQL)
            old.execSQL("INSERT INTO category VALUES ('A', 'A', 0)")
            old.execSQL("INSERT INTO channel VALUES (42, 'Canal 42', 'A', NULL, NULL, 42, 0, 0)")
            old.version = 3
        }

        val migrated = Room.databaseBuilder(context, DashDatabase::class.java, name)
            .addMigrations(DashDatabase.MIGRATION_3_4)
            .allowMainThreadQueries()
            .build()
        try {
            val migratedRepo = LiveRepository(migrated.liveDao(), unusedXtream(), unusedM3u())
            assertEquals("Canal 42", migrated.liveDao().channel(42)?.name)
            assertTrue(migratedRepo.toggleFavorite(42))
            migratedRepo.markWatched(42)
            assertEquals(listOf("Canal 42"), migratedRepo.favoriteCards().map { it.name })
            assertEquals(listOf("Canal 42"), migratedRepo.recentCards().map { it.name })
        } finally {
            migrated.close()
        }
    }

    private companion object {
        private val http = okhttp3.OkHttpClient()

        fun unusedXtream() = XtreamClient(http)

        fun unusedM3u() = M3uClient(http)

        /** Esquema da versão 3, como o Room 2.7 cria (o Room valida as tabelas ao abrir). */
        val V3_SCHEMA = listOf(
            "CREATE TABLE IF NOT EXISTS `category` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, " +
                "`position` INTEGER NOT NULL, PRIMARY KEY(`id`))",
            "CREATE TABLE IF NOT EXISTS `channel` (`streamId` INTEGER NOT NULL, `name` TEXT NOT NULL, " +
                "`categoryId` TEXT, `iconUrl` TEXT, `epgChannelId` TEXT, `number` INTEGER, " +
                "`position` INTEGER NOT NULL, `hasArchive` INTEGER NOT NULL, PRIMARY KEY(`streamId`))",
            "CREATE INDEX IF NOT EXISTS `index_channel_categoryId_position` ON `channel` (`categoryId`, `position`)",
            "CREATE TABLE IF NOT EXISTS `channel_staging` (`streamId` INTEGER NOT NULL, `name` TEXT NOT NULL, " +
                "`categoryId` TEXT, `iconUrl` TEXT, `epgChannelId` TEXT, `number` INTEGER, " +
                "`position` INTEGER NOT NULL, `hasArchive` INTEGER NOT NULL, PRIMARY KEY(`streamId`))",
            "CREATE TABLE IF NOT EXISTS `channel_source` (`channelId` INTEGER NOT NULL, `url` TEXT NOT NULL, " +
                "`quality` INTEGER NOT NULL, `seq` INTEGER NOT NULL, `headers` TEXT, PRIMARY KEY(`channelId`, `url`))",
            "CREATE TABLE IF NOT EXISTS `channel_source_staging` (`channelId` INTEGER NOT NULL, " +
                "`url` TEXT NOT NULL, `quality` INTEGER NOT NULL, `seq` INTEGER NOT NULL, `headers` TEXT, " +
                "PRIMARY KEY(`channelId`, `url`))",
        )
    }
}

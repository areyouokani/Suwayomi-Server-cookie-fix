package suwayomi.tachidesk.manga.impl

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.Response
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.manga.impl.util.source.GetSource
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.MangaMetaTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.test.ApplicationTest
import suwayomi.tachidesk.test.clearTables

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MangaOpportunisticUpdateTest : ApplicationTest() {
    companion object {
        private const val TEST_SOURCE_ID = 9876543210456L
    }

    @Suppress("OVERRIDE_DEPRECATION")
    private class FakeSource(
        private val onUpdate: (
            manga: SManga,
            chapters: List<SChapter>,
            fetchDetails: Boolean,
            fetchChapters: Boolean,
        ) -> SMangaUpdate,
    ) : HttpSource() {
        override val id: Long = TEST_SOURCE_ID
        override val name: String = "FakeSource"
        override val baseUrl: String = "https://example.test"
        override val lang: String = "en"
        override val supportsLatest: Boolean = false

        override suspend fun getMangaUpdate(
            manga: SManga,
            chapters: List<SChapter>,
            fetchDetails: Boolean,
            fetchChapters: Boolean,
        ): SMangaUpdate = onUpdate(manga, chapters, fetchDetails, fetchChapters)

        override fun popularMangaRequest(page: Int): Request = throw UnsupportedOperationException()

        override fun popularMangaParse(response: Response): MangasPage = throw UnsupportedOperationException()

        override fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException()

        override fun latestUpdatesParse(response: Response): MangasPage = throw UnsupportedOperationException()

        override fun searchMangaRequest(
            page: Int,
            query: String,
            filters: FilterList,
        ): Request = throw UnsupportedOperationException()

        override fun searchMangaParse(response: Response): MangasPage = throw UnsupportedOperationException()

        override fun mangaDetailsParse(response: Response): SManga = throw UnsupportedOperationException()

        override fun chapterListParse(response: Response): List<SChapter> = throw UnsupportedOperationException()

        override fun pageListParse(response: Response): List<Page> = throw UnsupportedOperationException()

        override fun imageUrlParse(response: Response): String = throw UnsupportedOperationException()
    }

    private fun insertManga(
        title: String = "Test Series",
        initialized: Boolean = false,
        description: String? = null,
        genre: String? = null,
        status: Int = SManga.UNKNOWN,
        lastFetchedAt: Long = 0L,
        chaptersLastFetchedAt: Long = 0L,
        memo: JsonObject = JsonObject(emptyMap()),
    ): Int =
        transaction {
            MangaTable
                .insertAndGetId {
                    it[MangaTable.title] = title
                    it[MangaTable.url] = "/series/$title"
                    it[MangaTable.sourceReference] = TEST_SOURCE_ID
                    it[MangaTable.initialized] = initialized
                    it[MangaTable.description] = description
                    it[MangaTable.genre] = genre
                    it[MangaTable.status] = status
                    it[MangaTable.lastFetchedAt] = lastFetchedAt
                    it[MangaTable.chaptersLastFetchedAt] = chaptersLastFetchedAt
                    it[MangaTable.memo] = memo
                }.value
        }

    private fun insertChapter(
        mangaId: Int,
        url: String,
        name: String,
        chapterNumber: Float,
        sourceOrder: Int,
        scanlator: String? = null,
        dateUpload: Long = 1_700_000_000_000L,
    ) {
        transaction {
            ChapterTable.insertAndGetId {
                it[ChapterTable.manga] = mangaId
                it[ChapterTable.url] = url
                it[ChapterTable.name] = name
                it[ChapterTable.chapter_number] = chapterNumber
                it[ChapterTable.sourceOrder] = sourceOrder
                it[ChapterTable.scanlator] = scanlator
                it[ChapterTable.date_upload] = dateUpload
                it[ChapterTable.memo] = JsonObject(emptyMap())
            }
        }
    }

    private fun copyLikeKeiSource(manga: SManga): SManga =
        SManga.create().apply {
            url = manga.url
            title = manga.title
            thumbnail_url = manga.thumbnail_url
            artist = manga.artist
            author = manga.author
            description = manga.description
            genre =
                manga.genre
                    ?.split(", ")
                    ?.map { it.trim() }
                    ?.filter { it.isNotBlank() }
                    ?.distinct()
                    ?.joinToString()
                    ?.ifEmpty { null }
            status = manga.status
            update_strategy = manga.update_strategy
            memo = manga.memo
            // KeiSource's SMangaUpdate unconditionally sets initialized = true even when returning `manga` unchanged
            initialized = true
        }

    private fun copyLikeKeiSource(chapters: List<SChapter>): List<SChapter> =
        chapters.map { ch ->
            SChapter.create().apply {
                url = ch.url
                name = ch.name
                chapter_number =
                    when {
                        ch.chapter_number == -2f -> -2f
                        !ch.chapter_number.isFinite() || ch.chapter_number < 0f -> -1f
                        else -> ch.chapter_number
                    }
                scanlator =
                    ch.scanlator
                        ?.split(", ")
                        ?.map { it.trim() }
                        ?.filter { it.isNotBlank() }
                        ?.distinct()
                        ?.joinToString()
                        ?.ifEmpty { null }
                date_upload = ch.date_upload
                memo = ch.memo
            }
        }

    @Test
    fun `persists opportunistically returned chapters when updateChapters is false`() =
        runBlocking {
            val source =
                FakeSource { manga, _, _, _ ->
                    val updatedManga =
                        SManga.create().apply {
                            url = manga.url
                            title = manga.title
                            description = "Full details"
                            status = SManga.COMPLETED
                        }
                    val returnedChapters =
                        listOf(
                            SChapter.create().apply {
                                url = "/ch/2"
                                name = "Chapter 2"
                                chapter_number = 2f
                            },
                            SChapter.create().apply {
                                url = "/ch/1"
                                name = "Chapter 1"
                                chapter_number = 1f
                            },
                        )
                    SMangaUpdate(updatedManga, returnedChapters)
                }
            GetSource.registerSource(TEST_SOURCE_ID to source)

            val mangaId = insertManga()

            Manga.updateMangaAndChapters(mangaId, updateManga = true, updateChapters = false)

            val mangaRow = transaction { MangaTable.selectAll().where { MangaTable.id eq mangaId }.first() }
            val chapters = transaction { ChapterTable.selectAll().where { ChapterTable.manga eq mangaId }.toList() }

            assertTrue(mangaRow[MangaTable.initialized])
            assertEquals("Full details", mangaRow[MangaTable.description])
            assertEquals(2, chapters.size)
            assertTrue(mangaRow[MangaTable.chaptersLastFetchedAt] > 0L)
        }

    @Test
    fun `persists opportunistically returned manga details when updateManga is false`() =
        runBlocking {
            val source =
                FakeSource { manga, _, _, _ ->
                    val updatedManga =
                        SManga.create().apply {
                            url = manga.url
                            title = manga.title
                            author = "Stan Lee"
                            description = "Updated synopsis"
                            genre = "Action, Sci-Fi"
                            status = SManga.COMPLETED
                            memo = buildJsonObject { put("k", "v") }
                        }
                    val returnedChapters =
                        listOf(
                            SChapter.create().apply {
                                url = "/ch/1"
                                name = "Chapter 1"
                                chapter_number = 1f
                            },
                        )
                    SMangaUpdate(updatedManga, returnedChapters)
                }
            GetSource.registerSource(TEST_SOURCE_ID to source)

            val mangaId = insertManga()

            Manga.updateMangaAndChapters(mangaId, updateManga = false, updateChapters = true)

            val mangaRow = transaction { MangaTable.selectAll().where { MangaTable.id eq mangaId }.first() }
            val chapters = transaction { ChapterTable.selectAll().where { ChapterTable.manga eq mangaId }.toList() }

            assertTrue(mangaRow[MangaTable.initialized])
            assertEquals("Stan Lee", mangaRow[MangaTable.author])
            assertEquals("Updated synopsis", mangaRow[MangaTable.description])
            assertEquals(SManga.COMPLETED, mangaRow[MangaTable.status])
            assertTrue(mangaRow[MangaTable.lastFetchedAt] > 0L)
            assertEquals(1, chapters.size)
        }

    @Test
    fun `does not mark manga initialized when KeiSource returns unchanged manga copy with updateManga false`() =
        runBlocking {
            val source =
                FakeSource { manga, _, _, _ ->
                    val returnedChapters =
                        listOf(
                            SChapter.create().apply {
                                url = "/ch/1"
                                name = "Chapter 1"
                                chapter_number = 1f
                            },
                        )
                    SMangaUpdate(copyLikeKeiSource(manga), returnedChapters)
                }
            GetSource.registerSource(TEST_SOURCE_ID to source)

            val mangaId =
                insertManga(
                    initialized = false,
                    genre = "Action,  Comedy, Action",
                    lastFetchedAt = 0L,
                )

            Manga.updateMangaAndChapters(mangaId, updateManga = false, updateChapters = true)

            val mangaRow = transaction { MangaTable.selectAll().where { MangaTable.id eq mangaId }.first() }
            val chapters = transaction { ChapterTable.selectAll().where { ChapterTable.manga eq mangaId }.toList() }

            assertFalse(mangaRow[MangaTable.initialized], "Unchanged copied manga must not flip initialized = true")
            assertEquals(0L, mangaRow[MangaTable.lastFetchedAt], "Unchanged copied manga must not bump lastFetchedAt")
            assertEquals(1, chapters.size)
        }

    @Test
    fun `does not rewrite chapters when KeiSource returns unchanged chapter copies with updateChapters false`() =
        runBlocking {
            val source =
                FakeSource { manga, chapters, _, _ ->
                    val updatedManga =
                        SManga.create().apply {
                            url = manga.url
                            title = manga.title
                            description = "Refreshed cover/details"
                        }
                    SMangaUpdate(updatedManga, copyLikeKeiSource(chapters))
                }
            GetSource.registerSource(TEST_SOURCE_ID to source)

            val mangaId = insertManga(chaptersLastFetchedAt = 12345L)
            insertChapter(
                mangaId = mangaId,
                url = "/ch/1",
                name = "Chapter 1",
                chapterNumber = -0.5f,
                sourceOrder = 1,
                scanlator = "GroupA,  GroupB, GroupA",
            )

            Manga.updateMangaAndChapters(mangaId, updateManga = true, updateChapters = false)

            val mangaRow = transaction { MangaTable.selectAll().where { MangaTable.id eq mangaId }.first() }
            assertEquals(
                12345L,
                mangaRow[MangaTable.chaptersLastFetchedAt],
                "Unchanged copied chapters must not rewrite chaptersLastFetchedAt",
            )
        }

    @Test
    fun `persists newly added chapters on existing manga when updateChapters is false`() =
        runBlocking {
            val source =
                FakeSource { manga, _, _, _ ->
                    val updatedManga =
                        SManga.create().apply {
                            url = manga.url
                            title = manga.title
                            description = "Refreshed details"
                        }
                    val returnedChapters =
                        listOf(
                            SChapter.create().apply {
                                url = "/ch/2"
                                name = "Chapter 2"
                                chapter_number = 2f
                            },
                            SChapter.create().apply {
                                url = "/ch/1"
                                name = "Chapter 1"
                                chapter_number = 1f
                            },
                        )
                    SMangaUpdate(updatedManga, returnedChapters)
                }
            GetSource.registerSource(TEST_SOURCE_ID to source)

            val mangaId = insertManga(chaptersLastFetchedAt = 12345L)
            insertChapter(mangaId, url = "/ch/1", name = "Chapter 1", chapterNumber = 1f, sourceOrder = 1)

            Manga.updateMangaAndChapters(mangaId, updateManga = true, updateChapters = false)

            val chapterCount = transaction { ChapterTable.selectAll().where { ChapterTable.manga eq mangaId }.count() }
            val mangaRow = transaction { MangaTable.selectAll().where { MangaTable.id eq mangaId }.first() }
            assertEquals(2L, chapterCount)
            assertTrue(mangaRow[MangaTable.chaptersLastFetchedAt] > 12345L)
        }

    @Test
    fun `does not throw or wipe chapters when source returns empty list with updateChapters false`() =
        runBlocking {
            val source =
                FakeSource { manga, _, _, _ ->
                    val updatedManga =
                        SManga.create().apply {
                            url = manga.url
                            title = manga.title
                            description = "Details only"
                        }
                    SMangaUpdate(updatedManga, emptyList())
                }
            GetSource.registerSource(TEST_SOURCE_ID to source)

            val emptyMangaId = insertManga(title = "empty-chapters")
            Manga.updateMangaAndChapters(emptyMangaId, updateManga = true, updateChapters = false)
            val emptyRow = transaction { MangaTable.selectAll().where { MangaTable.id eq emptyMangaId }.first() }
            assertTrue(emptyRow[MangaTable.initialized])
            assertEquals(0L, emptyRow[MangaTable.chaptersLastFetchedAt])

            val populatedMangaId = insertManga(title = "existing-chapters", chaptersLastFetchedAt = 54321L)
            insertChapter(populatedMangaId, url = "/ch/1", name = "Chapter 1", chapterNumber = 1f, sourceOrder = 1)
            Manga.updateMangaAndChapters(populatedMangaId, updateManga = true, updateChapters = false)
            val remainingChapters = transaction { ChapterTable.selectAll().where { ChapterTable.manga eq populatedMangaId }.count() }
            val populatedRow = transaction { MangaTable.selectAll().where { MangaTable.id eq populatedMangaId }.first() }
            assertEquals(1L, remainingChapters, "Existing chapters must not be wiped when updateChapters is false")
            assertEquals(54321L, populatedRow[MangaTable.chaptersLastFetchedAt])
        }

    @Test
    fun `still throws when updateChapters is true and source returns empty chapter list`() {
        val source =
            FakeSource { manga, _, _, _ ->
                SMangaUpdate(manga, emptyList())
            }
        GetSource.registerSource(TEST_SOURCE_ID to source)

        val mangaId = insertManga()

        val ex =
            assertThrows(Exception::class.java) {
                runBlocking {
                    Manga.updateMangaAndChapters(mangaId, updateManga = false, updateChapters = true)
                }
            }
        assertEquals("No chapters found", ex.message)
    }

    @AfterEach
    internal fun tearDown() {
        GetSource.unregisterSource(TEST_SOURCE_ID)
        clearTables(
            ChapterUserTable,
            ChapterTable,
            MangaMetaTable,
            MangaUserTable,
            MangaTable,
        )
    }
}

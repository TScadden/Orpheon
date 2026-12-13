package com.music.spotui.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The long-press playlist menu's rows (v51): every phone playlist can be
 * opened, emptied into another playlist, edited and deleted; "Sync with
 * source" belongs only to an imported playlist with a live source — a local
 * list has nothing to sync with, and neither has an import that came by file.
 */
class PhonePlaylistMenuItemsTest {

    @Test fun anImportedPlaylistWithALiveSourceOffersSync() {
        assertEquals(
            listOf(
                PhonePlaylistMenuItem.OPEN,
                PhonePlaylistMenuItem.ADD_ALL,
                PhonePlaylistMenuItem.SYNC,
                PhonePlaylistMenuItem.EDIT,
                PhonePlaylistMenuItem.DELETE,
            ),
            phonePlaylistMenuItems(isImported = true, canSync = true),
        )
    }

    @Test fun anImportedPlaylistWithoutASourceHasNoSync() {
        val items = phonePlaylistMenuItems(isImported = true, canSync = false)
        assertFalse(PhonePlaylistMenuItem.SYNC in items)
        assertEquals(4, items.size)
    }

    @Test fun aLocalPlaylistHasNoSync() {
        val items = phonePlaylistMenuItems(isImported = false, canSync = false)
        assertFalse(PhonePlaylistMenuItem.SYNC in items)
        assertEquals(
            listOf(
                PhonePlaylistMenuItem.OPEN,
                PhonePlaylistMenuItem.ADD_ALL,
                PhonePlaylistMenuItem.EDIT,
                PhonePlaylistMenuItem.DELETE,
            ),
            items,
        )
    }
}

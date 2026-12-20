package org.blindpilot.android

import org.junit.Assert.assertEquals
import org.junit.Test

class ModelPickerGroupsTest {
    private val models = listOf("alpha", "beta", "gamma", "delta", "epsilon", "zeta", "eta")

    @Test fun favouritesPinFirstThenRecentsThenRest() {
        val entries = ModelPickerGroups.arrange(models, listOf("gamma", "alpha"), listOf("zeta", "beta"))
        assertEquals(
            listOf("gamma" to "favourite", "alpha" to "favourite", "zeta" to "recent", "beta" to "recent",
                "delta" to "", "epsilon" to "", "eta" to ""),
            entries.map { it.model to it.group })
    }

    @Test fun recentsExcludeFavouritesAndUnknownModels() {
        val entries = ModelPickerGroups.arrange(models, listOf("beta"), listOf("beta", "gone", "delta"))
        assertEquals(listOf("beta", "delta"), entries.filter { it.group.isNotEmpty() }.map { it.model })
        assertEquals(models.size, entries.size)
        assertEquals(models.toSet(), entries.map { it.model }.toSet())
    }

    @Test fun recentsAreCapped() {
        val entries = ModelPickerGroups.arrange(models, emptyList(), models.reversed())
        assertEquals(ModelPickerGroups.MAX_RECENTS, entries.count { it.group == ModelPickerGroups.GROUP_RECENT })
        assertEquals(models.reversed().take(ModelPickerGroups.MAX_RECENTS), entries.filter { it.group == ModelPickerGroups.GROUP_RECENT }.map { it.model })
    }

    @Test fun noFavouritesOrRecentsKeepsGivenOrder() {
        assertEquals(models, ModelPickerGroups.arrange(models, emptyList(), emptyList()).map { it.model })
    }

    @Test fun toggleFavouriteAddsThenRemoves() {
        assertEquals(listOf("a", "b"), ModelPickerGroups.toggleFavourite(listOf("a"), "b"))
        assertEquals(listOf("a"), ModelPickerGroups.toggleFavourite(listOf("a", "b"), "b"))
    }

    @Test fun recordRecentMovesToFrontDeduplicatesAndCaps() {
        assertEquals(listOf("c", "a", "b"), ModelPickerGroups.recordRecent(listOf("a", "b", "c"), "c"))
        assertEquals(listOf("new", "a", "b", "c", "d"),
            ModelPickerGroups.recordRecent(listOf("a", "b", "c", "d", "e"), "new"))
    }

    @Test fun encodeDecodeRoundTrips() {
        val list = listOf("openai/gpt-5", "claude-sonnet", "a,b")
        assertEquals(list, ModelPickerGroups.decode(ModelPickerGroups.encode(list)))
        assertEquals(emptyList<String>(), ModelPickerGroups.decode(""))
        assertEquals(listOf("a", "b"), ModelPickerGroups.decode("a\n\n b \na"))
    }
}

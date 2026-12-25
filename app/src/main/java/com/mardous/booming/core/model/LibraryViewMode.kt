/*
 * Copyright (c) 2026 BoomingMusicDSP Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.mardous.booming.core.model

import androidx.annotation.IdRes
import androidx.annotation.LayoutRes
import com.mardous.booming.R

enum class LibraryListSize(
    val prefValue: Int,
    @LayoutRes val layoutRes: Int
) {
    Small(0, R.layout.item_list_small),
    Medium(1, R.layout.item_list),
    Large(2, R.layout.item_list_large);

    companion object {
        fun fromPrefValue(value: Int): LibraryListSize =
            entries.firstOrNull { it.prefValue == value } ?: Medium
    }
}

enum class LibraryViewMode(
    @IdRes val itemId: Int,
    val prefValue: String,
    val isGrid: Boolean,
    val listSize: LibraryListSize = LibraryListSize.Medium,
    val portraitColumns: Int = 1,
    val landscapeColumns: Int = 2
) {
    ListSmall(R.id.action_view_size_list_small, "list_small", isGrid = false, listSize = LibraryListSize.Small, portraitColumns = 1, landscapeColumns = 2),
    ListMedium(R.id.action_view_size_list_medium, "list_medium", isGrid = false, listSize = LibraryListSize.Medium, portraitColumns = 1, landscapeColumns = 2),
    ListLarge(R.id.action_view_size_list_large, "list_large", isGrid = false, listSize = LibraryListSize.Large, portraitColumns = 1, landscapeColumns = 2),
    GridSmall(R.id.action_view_size_grid_small, "grid_small", isGrid = true, portraitColumns = 4, landscapeColumns = 6),
    GridMedium(R.id.action_view_size_grid_medium, "grid_medium", isGrid = true, portraitColumns = 3, landscapeColumns = 5),
    GridLarge(R.id.action_view_size_grid_large, "grid_large", isGrid = true, portraitColumns = 2, landscapeColumns = 4);

    fun spanCount(isLandscape: Boolean): Int =
        if (isLandscape) landscapeColumns else portraitColumns

    @get:LayoutRes
    val layoutRes: Int
        get() = if (isGrid) R.layout.item_grid else listSize.layoutRes

    companion object {
        fun fromMenuItemId(@IdRes itemId: Int): LibraryViewMode? =
            entries.firstOrNull { it.itemId == itemId }

        fun fromPrefValue(value: String?): LibraryViewMode =
            entries.firstOrNull { it.prefValue == value } ?: ListMedium
    }
}

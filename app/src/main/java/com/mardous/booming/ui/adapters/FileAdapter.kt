/*
 * Copyright (c) 2025 Christians Martínez Alvarado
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

package com.mardous.booming.ui.adapters

import android.annotation.SuppressLint
import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil3.load
import coil3.request.allowHardware
import coil3.request.crossfade
import com.mardous.booming.R
import com.mardous.booming.coil.DEFAULT_SONG_IMAGE
import com.mardous.booming.coil.placeholderDrawableRes
import com.mardous.booming.coil.util.CoverThumbCache
import com.mardous.booming.core.model.action.SongClickBehavior
import com.mardous.booming.core.model.filesystem.FileSystemItem
import com.mardous.booming.core.model.filesystem.StorageDevice
import com.mardous.booming.core.model.sort.SortKey
import com.mardous.booming.core.sort.FileSortMode
import com.mardous.booming.data.model.Folder
import com.mardous.booming.data.model.Song
import com.mardous.booming.extensions.isActivated
import com.mardous.booming.extensions.media.asReadableTrackNumber
import com.mardous.booming.extensions.media.songInfo
import com.mardous.booming.extensions.plurals
import com.mardous.booming.extensions.resources.useAsIcon
import com.mardous.booming.extensions.utilities.buildInfoString
import com.mardous.booming.ui.IFileCallback
import com.mardous.booming.ui.component.base.AbsMultiSelectAdapter
import com.mardous.booming.ui.component.base.MediaEntryViewHolder
import com.mardous.booming.ui.component.menu.OnClickMenu
import com.mardous.booming.util.AudioFormatBadgeResolver

class FileAdapter(
    activity: FragmentActivity,
    files: List<FileSystemItem>,
    private val itemLayoutRes: Int,
    private var sortMode: FileSortMode,
    var songClickBehavior: SongClickBehavior,
    var playOptionAlwaysVisible: Boolean,
    private val callback: IFileCallback?,
) : AbsMultiSelectAdapter<FileAdapter.ViewHolder, FileSystemItem>(activity, R.menu.menu_media_selection) {

    private var attachedRecyclerView: RecyclerView? = null
    private val iconDrawableCache = HashMap<Int, Drawable?>()

    var files: List<FileSystemItem> = files
        private set

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRecyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        if (attachedRecyclerView === recyclerView) {
            attachedRecyclerView = null
        }
        super.onDetachedFromRecyclerView(recyclerView)
    }

    init {
        setHasStableIds(true)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val itemView = if (viewType == VIEW_TYPE_FOLDER || viewType == VIEW_TYPE_SONG) {
            LayoutInflater.from(parent.context).inflate(itemLayoutRes, parent, false)
        } else {
            LayoutInflater.from(parent.context).inflate(R.layout.item_list, parent, false)
        }
        return ViewHolder(itemView, viewType)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val file = files[position]
        val viewType = getItemViewType(position)
        val isChecked = isChecked(file)
        holder.isActivated = isChecked
        holder.menu?.isGone = isChecked || viewType == VIEW_TYPE_OTHER
        holder.play?.isGone = true
        holder.title?.text = getFileTitle(file)
        holder.text?.text = getFileText(holder, file)
        when {
            viewType == VIEW_TYPE_SONG -> {
                val isCompactGrid = (attachedRecyclerView?.layoutManager as? GridLayoutManager)
                    ?.spanCount?.let { it >= 4 } == true
                AudioFormatBadgeResolver.bind(holder.formatBadge, file as Song, compact = isCompactGrid)
                holder.image?.apply {
                    setPadding(0, 0, 0, 0)
                    imageTintList = null
                    load(file) {
                        size(CoverThumbCache.BUCKET_LIST)
                        crossfade(false)
                        allowHardware(true)
                        placeholderDrawableRes(holder.itemView.context, DEFAULT_SONG_IMAGE)
                    }
                }
            }
            file is Folder -> {
                AudioFormatBadgeResolver.clear(holder.formatBadge)
                holder.image?.apply {
                    setPadding(0, 0, 0, 0)
                    imageTintList = null
                    // Resolved recursively off main thread by FolderCoverFetcher + FolderCoverResolver.
                    load(file) {
                        size(CoverThumbCache.BUCKET_LIST)
                        crossfade(false)
                        allowHardware(true)
                        placeholderDrawableRes(holder.itemView.context, R.drawable.ic_folder_24dp)
                    }
                }
            }
            else -> {
                AudioFormatBadgeResolver.clear(holder.formatBadge)
                holder.image?.apply {
                    setImageDrawable(getFileIcon(holder, file))
                    useAsIcon()
                }
            }
        }
    }

    override fun onViewRecycled(holder: ViewHolder) {
        AudioFormatBadgeResolver.clear(holder.formatBadge)
        super.onViewRecycled(holder)
    }

    private fun getFileTitle(file: FileSystemItem): CharSequence {
        return if (file is Song) {
            file.title.ifBlank { file.fileName }
        } else {
            file.fileName
        }
    }

    private fun getFileText(holder: ViewHolder, file: FileSystemItem): CharSequence? {
        return when (file) {
            is Song -> when (sortMode.selectedKey) {
                SortKey.Track -> {
                    buildInfoString(
                        file.trackNumber
                            .asReadableTrackNumber()
                            .takeIf { it > 0 }?.toString() ?: "-",
                        file.songInfo()
                    )
                }

                else -> file.songInfo()
            }
            is Folder -> holder.itemView.context.plurals(R.plurals.x_items, file.musicFiles.size)
            else -> null
        }
    }

    private fun getFileIcon(holder: ViewHolder, file: FileSystemItem): Drawable? {
        val iconRes = when (file) {
            is StorageDevice -> file.iconRes
            else -> R.drawable.ic_folder_24dp
        }
        if (iconRes == 0) return null
        return iconDrawableCache.getOrPut(iconRes) {
            AppCompatResources.getDrawable(holder.itemView.context, iconRes)
        }
    }

    override fun getItemCount(): Int = files.size

    override fun getItemId(position: Int): Long = files[position].fileId

    override fun getItemViewType(position: Int): Int {
        return when(files[position]) {
            is Song -> VIEW_TYPE_SONG
            is Folder -> VIEW_TYPE_FOLDER
            else -> VIEW_TYPE_OTHER
        }
    }

    override fun getIdentifier(position: Int): FileSystemItem? {
        if (getItemViewType(position) == VIEW_TYPE_OTHER) {
            return null
        }
        return files[position]
    }

    override fun getName(item: FileSystemItem): String = item.fileName

    override fun onMultipleItemAction(menuItem: MenuItem, selection: List<FileSystemItem>) {
        callback?.filesMenuItemClick(selection, menuItem)
    }

    @SuppressLint("NotifyDataSetChanged")
    fun submitList(files: List<FileSystemItem>, sortMode: FileSortMode) {
        val oldFiles = this.files
        val sortChanged = this.sortMode != sortMode
        if (!sortChanged && oldFiles === files) {
            return
        }
        this.files = files
        this.sortMode = sortMode
        if (oldFiles.isEmpty() || files.isEmpty() || sortChanged) {
            notifyDataSetChanged()
            return
        }
        if (oldFiles.size == files.size && sameFileListContents(oldFiles, files)) {
            return
        }
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldFiles.size
            override fun getNewListSize(): Int = files.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                val a = oldFiles[oldItemPosition]
                val b = files[newItemPosition]
                return a.javaClass == b.javaClass && a.fileId == b.fileId && a.filePath == b.filePath
            }
            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                val a = oldFiles[oldItemPosition]
                val b = files[newItemPosition]
                return a.fileName == b.fileName && a.fileDateModified == b.fileDateModified &&
                    ((a as? Folder)?.musicFiles?.size == (b as? Folder)?.musicFiles?.size)
            }
        })
        diff.dispatchUpdatesTo(this)
    }

    private fun sameFileListContents(aList: List<FileSystemItem>, bList: List<FileSystemItem>): Boolean {
        for (i in aList.indices) {
            val a = aList[i]
            val b = bList[i]
            if (a.javaClass != b.javaClass || a.fileId != b.fileId || a.filePath != b.filePath) return false
            if (a.fileName != b.fileName || a.fileDateModified != b.fileDateModified) return false
            if ((a as? Folder)?.musicFiles?.size != (b as? Folder)?.musicFiles?.size) return false
        }
        return true
    }

    inner class ViewHolder(itemView: View, itemViewType: Int) : MediaEntryViewHolder(itemView) {
        private val currentFile: FileSystemItem?
            get() {
                val position = bindingAdapterPosition
                return if (position != RecyclerView.NO_POSITION && position in files.indices) {
                    files[position]
                } else {
                    null
                }
            }

        private val filePopupMenuResource: Int
            get() = when (itemViewType) {
                VIEW_TYPE_SONG -> R.menu.menu_item_song
                VIEW_TYPE_FOLDER -> R.menu.menu_item_directory
                else -> 0
            }

        override fun onClick(view: View) {
            val position = bindingAdapterPosition
            if (position == RecyclerView.NO_POSITION || position !in files.indices) return
            if (isInQuickSelectMode) {
                toggleChecked(position)
            } else {
                callback?.fileClick(files[position])
            }
        }

        override fun onLongClick(view: View): Boolean {
            val position = bindingAdapterPosition
            if (position == RecyclerView.NO_POSITION || position !in files.indices) return false
            toggleChecked(position)
            return true
        }

        init {
            text?.isVisible = (itemViewType == VIEW_TYPE_SONG || itemViewType == VIEW_TYPE_FOLDER)
            if (itemViewType != VIEW_TYPE_OTHER) {
                menu?.setOnClickListener(object : OnClickMenu() {
                    override val popupMenuRes: Int
                        get() = filePopupMenuResource

                    override fun onPreparePopup(menu: Menu) {
                        menu.findItem(R.id.action_play)
                            ?.isVisible = !songClickBehavior.isAbleToPlay || playOptionAlwaysVisible
                    }

                    override fun onMenuItemClick(item: MenuItem): Boolean {
                        val file = currentFile ?: return false
                        return callback?.fileMenuItemClick(file, item) == true
                    }
                })
            }
        }
    }

    companion object {
        const val VIEW_TYPE_OTHER = 0
        const val VIEW_TYPE_FOLDER = 1
        const val VIEW_TYPE_SONG = 2
    }
}

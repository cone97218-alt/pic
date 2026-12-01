package com.stvault.app.ui

import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView

/**
 * Reusable DiffUtil and incremental selection helpers shared across all module adapters
 * to eliminate full-list `notifyDataSetChanged()` redraws and flickering.
 */
object AdapterDiffUtils {

    fun <T> dispatchDiff(
        adapter: RecyclerView.Adapter<*>,
        oldList: List<T>,
        newList: List<T>,
        idOf: (T) -> String
    ) {
        if (oldList.isEmpty() && newList.isEmpty()) return
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldList.size
            override fun getNewListSize(): Int = newList.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                idOf(oldList[oldItemPosition]) == idOf(newList[newItemPosition])

            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldList[oldItemPosition] == newList[newItemPosition]
        })
        diff.dispatchUpdatesTo(adapter)
    }

    /**
     * Updates selection state incrementally:
     * - If entering/exiting selection mode, refreshes all visible items once.
     * - If toggling items within selection mode, notifies ONLY the toggled item indices (zero flicker!).
     */
    fun <T> dispatchSelectionDiff(
        adapter: RecyclerView.Adapter<*>,
        items: List<T>,
        oldMode: Boolean,
        newMode: Boolean,
        oldSelected: Set<String>,
        newSelected: Set<String>,
        idOf: (T) -> String
    ) {
        if (oldMode != newMode) {
            if (items.isNotEmpty()) adapter.notifyItemRangeChanged(0, items.size)
            return
        }
        if (oldSelected == newSelected) return
        val toggled = HashSet<String>(oldSelected.size + newSelected.size)
        for (id in oldSelected) if (id !in newSelected) toggled.add(id)
        for (id in newSelected) if (id !in oldSelected) toggled.add(id)
        if (toggled.isEmpty()) return
        for (i in items.indices) {
            if (idOf(items[i]) in toggled) {
                adapter.notifyItemChanged(i)
            }
        }
    }
}

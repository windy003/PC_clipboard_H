package com.example.clipboardviewer

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.example.clipboardviewer.databinding.ItemFavBinding

/** 列表行：显示序号与收藏条目。 */
data class FavRow(val number: Int, val item: FavItem)

class FavAdapter(
    private val onClick: (FavRow) -> Unit,
    private val onLongClick: (FavRow) -> Unit
) : RecyclerView.Adapter<FavAdapter.VH>() {

    private val rows = mutableListOf<FavRow>()

    @SuppressLint("NotifyDataSetChanged")
    fun submit(newRows: List<FavRow>) {
        rows.clear()
        rows.addAll(newRows)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemFavBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(rows[position])
    }

    override fun getItemCount(): Int = rows.size

    inner class VH(private val binding: ItemFavBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: FavRow) {
            binding.numberText.text = "${row.number}."
            binding.itemText.text = row.item.text.ifEmpty { "(空内容)" }
            if (row.item.description.isBlank()) {
                binding.itemDesc.visibility = View.GONE
            } else {
                binding.itemDesc.visibility = View.VISIBLE
                binding.itemDesc.text = row.item.description
            }
            binding.root.setOnClickListener { onClick(row) }
            binding.root.setOnLongClickListener {
                onLongClick(row)
                true
            }
        }
    }
}

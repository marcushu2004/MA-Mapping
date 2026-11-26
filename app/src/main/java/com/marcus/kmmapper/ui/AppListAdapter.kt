package com.marcus.kmmapper.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.marcus.kmmapper.R
import com.marcus.kmmapper.core.InstalledApp
import com.google.android.material.button.MaterialButton

class AppListAdapter(
    private val iconLoader: (InstalledApp) -> Drawable?,
    private val onClick: (InstalledApp) -> Unit,
    private val onLongClick: (InstalledApp, View) -> Unit
) : ListAdapter<InstalledApp, AppListAdapter.VH>(DIFF) {

    private val configured = HashSet<String>()

    fun setConfigured(packages: Set<String>) {
        configured.clear()
        configured.addAll(packages)
        notifyDataSetChanged()
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val icon: ImageView = v.findViewById(R.id.ivIcon)
        val label: TextView = v.findViewById(R.id.tvLabel)
        val pkg: TextView = v.findViewById(R.id.tvPackage)
        val badge: TextView = v.findViewById(R.id.tvBadge)
        val edit: MaterialButton = v.findViewById(R.id.btnEdit)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_app, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        holder.label.text = item.label
        holder.pkg.text = item.packageName
        holder.icon.setImageDrawable(iconLoader(item))
        val has = configured.contains(item.packageName)
        holder.badge.visibility = if (has) View.VISIBLE else View.GONE
        holder.edit.text = if (has) "映射" else "添加"
        holder.itemView.setOnClickListener { onClick(item) }
        holder.edit.setOnClickListener { onClick(item) }
        holder.itemView.setOnLongClickListener {
            onLongClick(item, holder.itemView)
            true
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<InstalledApp>() {
            override fun areItemsTheSame(a: InstalledApp, b: InstalledApp) =
                a.packageName == b.packageName

            override fun areContentsTheSame(a: InstalledApp, b: InstalledApp) =
                a.label == b.label && a.isGame == b.isGame
        }

        fun drawableToBitmap(d: Drawable, size: Int): Bitmap {
            if (d is BitmapDrawable && d.bitmap != null) {
                return Bitmap.createScaledBitmap(d.bitmap, size, size, true)
            }
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            d.setBounds(0, 0, size, size)
            d.draw(canvas)
            return bmp
        }
    }
}

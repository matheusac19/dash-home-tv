package com.dashhome.tv.core.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

data class CardItem(
    val id: Long,
    val title: String,
    val subtitle: String,
)

/**
 * Adapter de cards simples (texto) para fileiras D-Pad.
 * IDs estáveis para o RecyclerView reaproveitar views e preservar o foco.
 */
class CardAdapter(
    val items: List<CardItem>,
    /** true = card baixo, só com título (ex.: categorias). */
    private val compact: Boolean = false,
    private val onClick: (CardItem) -> Unit,
) : RecyclerView.Adapter<CardAdapter.Holder>() {

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = items[position].id

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val layout = if (compact) R.layout.dash_card_compact else R.layout.dash_card
        val view = LayoutInflater.from(parent.context).inflate(layout, parent, false)
        view.onFocusChangeListener = FocusScale
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.title.text = item.title
        holder.subtitle?.text = item.subtitle
        holder.itemView.setOnClickListener { onClick(item) }
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.dash_card_title)
        val subtitle: TextView? = view.findViewById(R.id.dash_card_subtitle)
    }
}

/** Foco leve: só escala (sem sombra/elevação, que custam GPU em hardware fraco). */
private object FocusScale : View.OnFocusChangeListener {
    private const val SCALE = 1.08f
    private const val DURATION_MS = 120L

    override fun onFocusChange(v: View, hasFocus: Boolean) {
        val target = if (hasFocus) SCALE else 1f
        v.animate().scaleX(target).scaleY(target).setDuration(DURATION_MS).start()
    }
}

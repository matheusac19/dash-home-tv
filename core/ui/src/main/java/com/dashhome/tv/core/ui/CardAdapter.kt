package com.dashhome.tv.core.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

data class CardItem(
    val id: Long,
    val title: String,
    val subtitle: String,
    /** Logo do canal (só nos cartões grandes). */
    val logoUrl: String? = null,
    /** ID do canal no guia de programação, se houver. */
    val epgId: String? = null,
)

/**
 * Adapter de cards simples para fileiras D-Pad.
 * IDs estáveis para o RecyclerView reaproveitar views e preservar o foco.
 * A lista cresce por [append] (paginação) e um cartão muda por [update] (ex.: virou favorito).
 */
class CardAdapter(
    items: List<CardItem>,
    /** true = card baixo, só com título (ex.: categorias). */
    private val compact: Boolean = false,
    /** Carregador de logos; null = cartões só com texto. */
    private val logos: LogoLoader? = null,
    /** Segurar OK (ou toque longo). Devolve true se tratou. */
    private val onLongClick: ((CardItem) -> Boolean)? = null,
    /** Texto extra calculado na hora de desenhar (ex.: programa no ar); null = só o subtítulo. */
    private val detail: ((CardItem) -> String?)? = null,
    private val onClick: (CardItem) -> Unit,
) : RecyclerView.Adapter<CardAdapter.Holder>() {

    private val items = ArrayList(items)

    init {
        setHasStableIds(true)
    }

    val size: Int get() = items.size

    fun itemAt(position: Int): CardItem? = items.getOrNull(position)

    fun indexOf(id: Long): Int = items.indexOfFirst { it.id == id }

    fun append(more: List<CardItem>) {
        if (more.isEmpty()) return
        val start = items.size
        items.addAll(more)
        notifyItemRangeInserted(start, more.size)
    }

    /** Redesenha todos os cartões (ex.: o guia mudou). Mesmos IDs: o foco não se perde. */
    fun refreshDetails() {
        if (items.isNotEmpty()) notifyItemRangeChanged(0, items.size, PAYLOAD_DETAIL)
    }

    fun update(item: CardItem) {
        val index = indexOf(item.id)
        if (index < 0) return
        items[index] = item
        notifyItemChanged(index)
    }

    override fun getItemId(position: Int): Long = items[position].id

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val layout = if (compact) R.layout.dash_card_compact else R.layout.dash_card
        val view = LayoutInflater.from(parent.context).inflate(layout, parent, false)
        view.onFocusChangeListener = FocusScale
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        // Só o texto do guia mudou: não recarrega a logo (evita piscar).
        if (payloads.isNotEmpty() && payloads.all { it === PAYLOAD_DETAIL }) {
            bindSubtitle(holder, items[position])
        } else {
            onBindViewHolder(holder, position)
        }
    }

    private fun bindSubtitle(holder: Holder, item: CardItem) {
        val extra = detail?.invoke(item)
        holder.subtitle?.text = when {
            extra.isNullOrEmpty() -> item.subtitle
            item.subtitle.isEmpty() -> extra
            else -> "${item.subtitle} · $extra"
        }
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.title.text = item.title
        bindSubtitle(holder, item)
        holder.itemView.setOnClickListener { onClick(item) }
        holder.itemView.setOnLongClickListener(onLongClick?.let { handler -> View.OnLongClickListener { handler(item) } })
        holder.itemView.isLongClickable = onLongClick != null
        val logo = holder.logo ?: return
        holder.showLogo(false)
        val loader = logos
        if (loader == null || item.logoUrl == null) {
            loader?.cancel(logo)
            logo.setImageDrawable(null)
            return
        }
        loader.load(item.logoUrl, logo) { shown -> holder.showLogo(shown) }
    }

    override fun onViewRecycled(holder: Holder) {
        holder.logo?.let { logos?.cancel(it) }
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.dash_card_title)
        val subtitle: TextView? = view.findViewById(R.id.dash_card_subtitle)
        val logo: ImageView? = view.findViewById(R.id.dash_card_logo)

        /** Com logo, o nome fica numa linha só embaixo dela. */
        fun showLogo(shown: Boolean) {
            logo?.visibility = if (shown) View.VISIBLE else View.GONE
            title.maxLines = if (shown) 1 else 2
        }
    }
}

private val PAYLOAD_DETAIL = Any()

/** Foco leve: só escala (sem sombra/elevação, que custam GPU em hardware fraco). */
private object FocusScale : View.OnFocusChangeListener {
    private const val SCALE = 1.08f
    private const val DURATION_MS = 120L

    override fun onFocusChange(v: View, hasFocus: Boolean) {
        val target = if (hasFocus) SCALE else 1f
        v.animate().scaleX(target).scaleY(target).setDuration(DURATION_MS).start()
    }
}

package com.dashhome.tv.core.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.recyclerview.widget.RecyclerView

data class CardItem(
    val id: Long,
    val title: String,
    val subtitle: String,
    /** Logo do canal (só nos cartões grandes). */
    val logoUrl: String? = null,
    /** ID do canal no guia de programação, se houver. */
    val epgId: String? = null,
    /** Texto curto à direita do nome (ex.: "12 ★"). */
    val badge: String? = null,
    /** Ícone à esquerda do texto (só nos chips); 0 = sem ícone. */
    @DrawableRes val iconRes: Int = 0,
)

/** O que o guia diz do canal agora: texto da linha de baixo e quanto do programa já passou (0..1). */
data class CardDetail(val text: String, val progress: Float? = null)

/**
 * Adapter de cards para fileiras D-Pad: cartões de canal (logo, nome, programa no ar) ou chips
 * (ações e categorias, com [activatedId] destacando a categoria aberta).
 * IDs estáveis para o RecyclerView reaproveitar views e preservar o foco.
 * A lista cresce por [append] (paginação) e um cartão muda por [update] (ex.: virou favorito).
 */
class CardAdapter(
    items: List<CardItem>,
    /** true = chip baixo, só com título (ex.: categorias). */
    private val compact: Boolean = false,
    /** Carregador de logos; null = cartões só com texto. */
    private val logos: LogoLoader? = null,
    /** Segurar OK (ou toque longo). Devolve true se tratou. */
    private val onLongClick: ((CardItem) -> Boolean)? = null,
    /** Programa no ar, calculado na hora de desenhar; null = só o subtítulo. */
    private val detail: ((CardItem) -> CardDetail?)? = null,
    private val onClick: (CardItem) -> Unit,
) : RecyclerView.Adapter<CardAdapter.Holder>() {

    private val items = ArrayList(items)

    init {
        setHasStableIds(true)
    }

    val size: Int get() = items.size

    /** Cartão em destaque (ex.: a categoria cuja fileira está aberta). */
    var activatedId: Long? = null
        set(value) {
            if (field == value) return
            val old = field?.let(::indexOf) ?: -1
            field = value
            if (old >= 0) notifyItemChanged(old, PAYLOAD_STATE)
            val new = value?.let(::indexOf) ?: -1
            if (new >= 0) notifyItemChanged(new, PAYLOAD_STATE)
        }

    fun itemAt(position: Int): CardItem? = items.getOrNull(position)

    fun indexOf(id: Long): Int = items.indexOfFirst { it.id == id }

    fun append(more: List<CardItem>) {
        if (more.isEmpty()) return
        val start = items.size
        items.addAll(more)
        notifyItemRangeInserted(start, more.size)
    }

    /** Redesenha a linha do guia de todos os cartões. Mesmos IDs: o foco não se perde. */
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
        // Só o guia ou o destaque mudou: não recarrega a logo (evita piscar).
        if (payloads.isNotEmpty() && payloads.all { it === PAYLOAD_DETAIL || it === PAYLOAD_STATE }) {
            val item = items[position]
            if (payloads.any { it === PAYLOAD_DETAIL }) bindDetail(holder, item)
            holder.itemView.isActivated = item.id == activatedId
        } else {
            onBindViewHolder(holder, position)
        }
    }

    private fun bindDetail(holder: Holder, item: CardItem) {
        val subtitle = holder.subtitle ?: return
        val info = detail?.invoke(item)
        subtitle.text = info?.text?.takeIf { it.isNotEmpty() } ?: item.subtitle
        val fraction = info?.progress
        holder.progress?.let { bar ->
            bar.visibility = if (fraction == null) View.INVISIBLE else View.VISIBLE
            if (fraction != null) bar.progress = (fraction.coerceIn(0f, 1f) * bar.max).toInt()
        }
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.title.text = item.title
        holder.badge?.let { badge ->
            badge.text = item.badge.orEmpty()
            badge.visibility = if (item.badge.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
        if (compact) holder.title.setCompoundDrawablesRelativeWithIntrinsicBounds(item.iconRes, 0, 0, 0)
        holder.itemView.isActivated = item.id == activatedId
        bindDetail(holder, item)
        holder.itemView.setOnClickListener { onClick(item) }
        holder.itemView.setOnLongClickListener(onLongClick?.let { handler -> View.OnLongClickListener { handler(item) } })
        holder.itemView.isLongClickable = onLongClick != null
        holder.initials?.text = initialsOf(item.title)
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
        val badge: TextView? = view.findViewById(R.id.dash_card_badge)
        val progress: ProgressBar? = view.findViewById(R.id.dash_card_progress)
        val logo: ImageView? = view.findViewById(R.id.dash_card_logo)
        val initials: TextView? = view.findViewById(R.id.dash_card_initials)

        /** Sem logo (lista sem tvg-logo ou falhou), a caixa mostra as iniciais do canal. */
        fun showLogo(shown: Boolean) {
            logo?.visibility = if (shown) View.VISIBLE else View.GONE
            initials?.visibility = if (shown) View.GONE else View.VISIBLE
        }
    }

    companion object {
        /** "Canal Notícias 24h" → "CN2": até 3 iniciais de palavras com letra ou número. */
        fun initialsOf(title: String): String =
            title.split(' ', '-', '_', '|', '.')
                .mapNotNull { word -> word.firstOrNull { it.isLetterOrDigit() } }
                .take(3)
                .joinToString("")
                .uppercase()
    }
}

private val PAYLOAD_DETAIL = Any()
private val PAYLOAD_STATE = Any()

/** Foco leve: só escala (sem sombra/elevação, que custam GPU em hardware fraco). */
private object FocusScale : View.OnFocusChangeListener {
    private const val SCALE = 1.06f
    private const val DURATION_MS = 120L

    override fun onFocusChange(v: View, hasFocus: Boolean) {
        val target = if (hasFocus) SCALE else 1f
        v.animate().scaleX(target).scaleY(target).setDuration(DURATION_MS).start()
    }
}

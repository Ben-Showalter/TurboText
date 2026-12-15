package com.turbotext.app

import android.content.Context
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView

/**
 * Message bubbles for a conversation.
 *
 * Kept cheap to bind for smooth D-pad scrolling: moving the selection
 * repaints only the two rows involved (not every visible row), list
 * refreshes are diffed, bubble backgrounds are built once and reused,
 * and pictures are decoded at thumbnail size on a shared background
 * thread (see ThumbnailLoader).
 */
class MessageAdapter(private var items: List<Message>, private var hasMore: Boolean = false) :
    RecyclerView.Adapter<MessageAdapter.VH>() {

    companion object {
        /** Payload for "only the selection highlight changed". */
        private const val PAYLOAD_SELECTION = "sel"

        /** Corner radius of every bubble, text and photo alike. */
        private const val BUBBLE_RADIUS_DP = 12f

        /** The photo's margin inside its frame (item_message.xml). */
        private const val PHOTO_INSET_DP = 3f

        /** The tail under the bubble's sender-side corner. */
        private const val TAIL_WIDTH_DP = 8f
        private const val TAIL_HEIGHT_DP = 6f

        /** bubbleText's padding (item_message.xml), plus the tail's height
         *  at the bottom. */
        private const val TEXT_PADDING_DP = 10f
    }

    /** Position in the *adapter's own* index space (including the Load
     *  More row, if present) — matches what LinearLayoutManager's
     *  findLastVisibleItemPosition() returns, which is what drives the
     *  scroll-based selection in ConversationActivity. */
    private var selectedPosition: Int? = null

    /** id of the voice-message row currently playing, so its bubble can
     *  show a ■ / "Playing…" state. Null when nothing is playing. */
    private var playingAudioId: Long? = null

    private var theme: AppTheme? = null

    /** Words of the search being shown (Search Messages), highlighted in
     *  every bubble's text; empty when not searching. */
    var searchWords: List<String> = emptyList()
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    /** [text] with every search word marked: the accent as background,
     *  bold, in the bubble's own colour so it stands out. */
    private fun highlight(text: CharSequence, theme: AppTheme): CharSequence {
        if (searchWords.isEmpty()) return text
        val ranges = MessageSearch.ranges(text, searchWords)
        if (ranges.isEmpty()) return text
        val span = android.text.SpannableString(text)
        for (range in ranges) {
            val end = range.last + 1
            span.setSpan(android.text.style.BackgroundColorSpan(theme.accent), range.first, end, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            span.setSpan(android.text.style.ForegroundColorSpan(theme.background), range.first, end, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            span.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), range.first, end, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return span
    }
    private var attachedTo: RecyclerView? = null

    override fun onAttachedToRecyclerView(rv: RecyclerView) { attachedTo = rv }
    override fun onDetachedFromRecyclerView(rv: RecyclerView) { attachedTo = null }

    /** Adapter position the scroll bar should mark: the selected message
     *  while browsing, otherwise the newest one. */
    fun scrollbarPosition(): Int? = selectedPosition ?: (itemCount - 1).takeIf { it >= 0 }

    /** Bubble background prototypes, one per (kind, side, selected)
     *  combination. Each view gets its own instance via newDrawable() —
     *  a single Drawable can't be shared between views of different
     *  sizes — but that's a cheap copy of already-built state rather
     *  than a fresh BubbleDrawable per bind. */
    private val bubbleProtos = HashMap<String, Drawable>()

    /** A wallpaper is behind the messages (ConversationWallpaper): bubble
     *  fills let it show through a little. */
    var translucentBubbles = false
        set(value) {
            if (field == value) return
            field = value
            bubbleProtos.clear()
            themeGeneration++
            notifyDataSetChanged()
        }

    /** Bumped on a theme change so every row's cached background key
     *  goes stale and gets rebuilt in the new colors. */
    private var themeGeneration = 0

    /** Called by ConversationActivity when it starts/stops voice-message
     *  playback, so the bubble reflects it. Only the affected rows are
     *  rebound. */
    fun setPlayingAudioId(id: Long?) {
        if (playingAudioId == id) return
        val old = playingAudioId
        playingAudioId = id
        positionOfMessage(old)?.let { notifyItemChanged(it) }
        positionOfMessage(id)?.let { notifyItemChanged(it) }
    }

    private fun positionOfMessage(id: Long?): Int? {
        if (id == null) return null
        val i = items.indexOfFirst { it.id == id && it.audioUri != null }
        return if (i < 0) null else i + (if (hasMore) 1 else 0)
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val root: LinearLayout = view as LinearLayout
        val bubbleColumn: LinearLayout = view.findViewById(R.id.bubbleColumn)
        val avatar: ImageView = view.findViewById(R.id.senderAvatar)
        val text: TextView = view.findViewById(R.id.bubbleText)
        val time: TextView = view.findViewById(R.id.bubbleTime)
        val reactions: TextView = view.findViewById(R.id.bubbleReactions)
        val imageFrame: View = view.findViewById(R.id.bubbleImageFrame)
        val image: ImageView = view.findViewById(R.id.bubbleImage)
        val playOverlay: View = view.findViewById(R.id.playOverlay)
        val morePhotosBadge: TextView = view.findViewById(R.id.morePhotosBadge)

        /** Which bubble background each view currently has, so a rebind
         *  with the same look doesn't replace it. */
        var textBgKey: String? = null
        /** A new message at the bottom: SlideUpItemAnimator slides it in. */
        var slideIn = false
        var imageBgKey: String? = null

        init {
            // Crops the bitmap itself to rounded corners (a background
            // alone wouldn't — it sits behind a rectangular image). The
            // selection border is drawn on imageFrame's own background.
            image.clipToOutline = true
            image.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    // Inset by the frame's 3dp margin, so the photo's
                    // corners run parallel to the frame's 12dp ones.
                    val radius = (BUBBLE_RADIUS_DP - PHOTO_INSET_DP) * view.resources.displayMetrics.density
                    outline.setRoundRect(0, 0, view.width, view.height, radius)
                }
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_message, parent, false)
        return VH(view)
    }

    private fun themeFor(context: Context): AppTheme =
        theme ?: ThemeHelper.getCurrentTheme(context).also {
            theme = it
        }

    /** A rounded bubble — selection shows as a border around the
     *  bubble's own color. When [stripeOnLeft] is non-null, an accent
     *  stripe runs down that side, inside the same rounded outline. */
    private fun buildBubble(
        context: Context, theme: AppTheme, fillColor: Int, isSelected: Boolean, stripeOnLeft: Boolean?
    ): Drawable {
        val density = context.resources.displayMetrics.density
        return BubbleDrawable(
            BubbleDrawable.State(
                // About 88% opaque over a wallpaper, fully otherwise.
                fillColor = if (translucentBubbles) (fillColor and 0x00FFFFFF) or (0xE0 shl 24) else fillColor,
                radius = BUBBLE_RADIUS_DP * density,
                stripeOnLeft = stripeOnLeft,
                stripeColor = theme.accentLight,
                stripeWidth = 5f * density,
                strokeColor = theme.accent,
                strokeWidth = if (isSelected) 2.5f * density else 0f,
                // The tail sits on the same side as the stripe: the
                // sender's side.
                tailOnLeft = stripeOnLeft,
                tailWidth = TAIL_WIDTH_DP * density,
                tailHeight = TAIL_HEIGHT_DP * density,
            )
        )
    }

    private fun bubble(context: Context, kind: String, outgoing: Boolean?, selected: Boolean): Pair<String, Drawable> {
        val t = themeFor(context)
        val key = "$themeGeneration|$kind|$outgoing|$selected"
        val proto = bubbleProtos.getOrPut(key) {
            when (outgoing) {
                null -> buildBubble(context, t, t.surface, selected, null)
                true -> buildBubble(context, t, t.bubbleOutgoing, selected, stripeOnLeft = false)
                false -> buildBubble(context, t, t.bubbleIncoming, selected, stripeOnLeft = true)
            }
        }
        return key to (proto.constantState?.newDrawable(context.resources) ?: proto)
    }

    private fun setTextBubble(holder: VH, kind: String, outgoing: Boolean?, selected: Boolean) {
        val key = "$themeGeneration|$kind|$outgoing|$selected"
        if (holder.textBgKey == key) return
        holder.text.background = bubble(holder.itemView.context, kind, outgoing, selected).second
        // Room under the text for the tail (the Load More row has none).
        val density = holder.itemView.resources.displayMetrics.density
        val pad = (TEXT_PADDING_DP * density).toInt()
        val tail = if (outgoing != null) (TAIL_HEIGHT_DP * density).toInt() else 0
        holder.text.setPadding(pad, pad, pad, pad + tail)
        holder.textBgKey = key
    }

    private fun setImageBubble(holder: VH, outgoing: Boolean, selected: Boolean) {
        val key = "$themeGeneration|image|$outgoing|$selected"
        if (holder.imageBgKey == key) return
        holder.imageFrame.background = bubble(holder.itemView.context, "image", outgoing, selected).second
        val tail = (TAIL_HEIGHT_DP * holder.itemView.resources.displayMetrics.density).toInt()
        holder.imageFrame.setPadding(0, 0, 0, tail)
        holder.imageBgKey = key
    }

    /** "👍 2  ❤️" under the bubble: each emoji, with a count when more
     *  than one person used it. */
    private fun bindReactions(holder: VH, msg: Message, theme: AppTheme) {
        if (msg.reactions.isEmpty()) {
            holder.reactions.visibility = View.GONE
            return
        }
        holder.reactions.visibility = View.VISIBLE
        // iPhone style: a small badge over the bubble's bottom corner, on
        // its outer side (the row's gravity), clear of a group avatar.
        val density = holder.reactions.resources.displayMetrics.density
        holder.reactions.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 12 * density
            setColor(theme.surface2)
            setStroke((1 * density).toInt().coerceAtLeast(1), theme.background)
        }
        (holder.reactions.layoutParams as? android.widget.LinearLayout.LayoutParams)?.let { lp ->
            // In from the screen edge on the bubble's outer side, clear of a
            // group sender's avatar on the inner side.
            val outer = (16 * density).toInt()
            val start = if (msg.isOutgoing) (6 * density).toInt()
            else if (msg.senderName != null) (40 * density).toInt() else outer
            val end = if (msg.isOutgoing) outer else (6 * density).toInt()
            if (lp.marginStart != start || lp.marginEnd != end) {
                lp.marginStart = start
                lp.marginEnd = end
                holder.reactions.layoutParams = lp
            }
        }
        // Newer emoji this phone can't draw show as a close older one.
        holder.reactions.text = msg.reactions.groupingBy { ReactionDisplay.shown(it.emoji, EmojiUsage::drawable) }
            .eachCount().entries
            .joinToString("  ") { (emoji, count) -> if (count > 1) "$emoji $count" else emoji }
        holder.reactions.setTextColor(theme.textPrimary)
    }

    /** Sender name (incoming messages in a group thread) goes in accent
     *  color right next to the timestamp, e.g. "Sarah · 3:45 PM". */
    private fun buildTimeLabel(msg: Message, theme: AppTheme): CharSequence {
        val timeText = DateLabels.forMessage(msg.date) + if (msg.edited) " · Edited" else ""
        val statusWord = when (msg.sendStatus) {
            "sending" -> "Sending"
            "waiting" -> "Waiting for signal"
            "scheduled" -> ScheduleLabels.bubbleStatus(msg.date)
            "sent" -> "Sent"
            "delivered" -> "Delivered"
            "partially_delivered" -> "Delivered to ${msg.deliveredTo} of ${msg.recipientCount}"
            "not_delivered" -> "Not delivered"
            "failed" -> "Failed"
            else -> null
        }
        val senderName = msg.senderName

        if (senderName == null && statusWord == null) return timeText

        val sb = StringBuilder()
        var senderRange: IntRange? = null
        var statusRange: IntRange? = null

        if (senderName != null) {
            senderRange = 0 until senderName.length
            sb.append(senderName).append(" · ")
        }
        sb.append(timeText)
        if (statusWord != null) {
            sb.append(" · ")
            val start = sb.length
            sb.append(statusWord)
            statusRange = start until sb.length
        }

        val spannable = android.text.SpannableString(sb.toString())
        senderRange?.let {
            // Same color as the sender's avatar, so the two read as a pair.
            val color = AvatarLoader.colorFor(msg.address)
            spannable.setSpan(
                android.text.style.ForegroundColorSpan(color),
                it.first, it.last + 1, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        statusRange?.let {
            // Other status words follow the time line's own colour (which
            // a Conversation Background changes to contrast).
            val failed = msg.sendStatus == "failed" || msg.sendStatus == "not_delivered"
            if (!failed) return@let
            val color = 0xFFCC3333.toInt()
            spannable.setSpan(
                android.text.style.ForegroundColorSpan(color),
                it.first, it.last + 1, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return spannable
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_SELECTION }) {
            bindSelection(holder, position)
        } else {
            onBindViewHolder(holder, position)
        }
    }

    /** Just the highlight border — the cheap path for D-pad moves. */
    private fun bindSelection(holder: VH, position: Int) {
        val isSelected = position == selectedPosition
        if (hasMore && position == 0) {
            setTextBubble(holder, "more", null, isSelected)
            return
        }
        val msg = items.getOrNull(if (hasMore) position - 1 else position) ?: return
        setTextBubble(holder, "text", msg.isOutgoing, isSelected)
        if (holder.imageFrame.visibility == View.VISIBLE) setImageBubble(holder, msg.isOutgoing, isSelected)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val context = holder.itemView.context
        val theme = themeFor(context)
        val isSelected = position == selectedPosition

        if (hasMore && position == 0) {
            holder.imageFrame.visibility = View.GONE
            holder.avatar.visibility = View.GONE
            holder.time.text = ""
            holder.reactions.visibility = View.GONE
            holder.text.visibility = View.VISIBLE
            holder.text.text = "Load More"
            holder.text.gravity = Gravity.CENTER
            holder.root.gravity = Gravity.CENTER
            holder.bubbleColumn.gravity = Gravity.CENTER
            setTextBubble(holder, "more", null, isSelected)
            holder.text.setTextColor(theme.accent)
            return
        }

        val msg = items[if (hasMore) position - 1 else position]
        holder.slideIn = slideKeys.remove(msg.id to msg.isMms)
        holder.time.text = buildTimeLabel(msg, theme)
        bindReactions(holder, msg, theme)
        // On a Conversation Background, ConversationActivity recolours
        // this to contrast with the picture behind it (BackgroundContrast).
        holder.time.setTextColor(theme.textSecondary)
        if (!translucentBubbles) holder.time.setShadowLayer(0f, 0f, 0f, 0)

        // Default alignment for a plain text bubble — the voice-message
        // branch overrides this to CENTER, so reset it for recycled rows.
        holder.text.gravity = Gravity.START
        holder.playOverlay.visibility = View.GONE
        holder.morePhotosBadge.visibility = View.GONE

        when {
            msg.imageUri != null -> {
                holder.imageFrame.visibility = View.VISIBLE
                val px = (180 * context.resources.displayMetrics.density).toInt()
                ThumbnailLoader.load(holder.image, msg.imageUri, px)
                // The rest open in the viewer (OK, then Left/Right).
                if (msg.imageUris.size > 1) {
                    holder.morePhotosBadge.text = "+${msg.imageUris.size - 1}"
                    holder.morePhotosBadge.visibility = View.VISIBLE
                }
                holder.text.visibility = if (msg.body.isNotEmpty()) View.VISIBLE else View.GONE
                holder.text.text = highlight(msg.body, theme)
            }
            msg.videoUri != null -> {
                holder.imageFrame.visibility = View.VISIBLE
                holder.playOverlay.visibility = View.VISIBLE
                val px = (180 * context.resources.displayMetrics.density).toInt()
                ThumbnailLoader.load(holder.image, msg.videoUri, px, isVideo = true)
                holder.text.visibility = if (msg.body.isNotEmpty()) View.VISIBLE else View.GONE
                holder.text.text = highlight(msg.body, theme)
            }
            msg.audioUri != null -> {
                holder.imageFrame.visibility = View.GONE
                holder.text.visibility = View.VISIBLE
                holder.text.gravity = Gravity.CENTER
                val playing = playingAudioId == msg.id
                // ■ (stop) and ▶ (play) are plain geometric-shapes glyphs
                // that render on this device's stock font; ⏯/⏸ do not.
                val symbol = if (playing) "■" else "▶"
                val label = if (playing) "Playing… (OK to stop)" else "Voice message"
                val caption = if (msg.body.isNotEmpty()) "\n${msg.body}" else ""
                val span = android.text.SpannableString("$symbol\n$label$caption")
                span.setSpan(
                    android.text.style.RelativeSizeSpan(2.0f),
                    0, symbol.length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                holder.text.text = highlight(span, theme)
            }
            msg.fileUri != null -> {
                holder.imageFrame.visibility = View.GONE
                holder.text.visibility = View.VISIBLE
                val name = msg.fileName ?: msg.fileMime ?: "File"
                val caption = if (msg.body.isNotEmpty()) "\n${msg.body}" else ""
                holder.text.text = highlight("📎 $name\nOK to open$caption", theme)
            }
            msg.mmsDownloadPending -> {
                holder.imageFrame.visibility = View.GONE
                holder.text.visibility = View.VISIBLE
                holder.text.text = "⬇ Multimedia message — press OK to download"
            }
            msg.isUnretrievedMms -> {
                holder.imageFrame.visibility = View.GONE
                holder.text.visibility = View.VISIBLE
                holder.text.text = "⚠ Could not download and parse MMS"
            }
            msg.vcardUri != null -> {
                holder.imageFrame.visibility = View.GONE
                holder.text.visibility = View.VISIBLE
                // The message's own text, when it came with the card, goes below.
                val caption = if (msg.body.isNotEmpty()) "\n${msg.body}" else ""
                holder.text.text = highlight("📇 Contact card — see Options to import$caption", theme)
            }
            else -> {
                holder.imageFrame.visibility = View.GONE
                holder.text.visibility = View.VISIBLE
                holder.text.text = highlight(msg.body, theme)
            }
        }

        val gravity = if (msg.isOutgoing) Gravity.END else Gravity.START
        holder.root.gravity = gravity
        holder.bubbleColumn.gravity = gravity

        // Avatar next to incoming messages in group threads only — in a
        // one-to-one thread it'd just repeat the same face every row.
        if (!msg.isOutgoing && msg.senderName != null) {
            holder.avatar.visibility = View.VISIBLE
            AvatarLoader.bind(holder.avatar, msg.address, msg.senderName)
        } else {
            holder.avatar.visibility = View.GONE
        }

        // Stripe on the bubble's outer edge: right for outgoing, left for
        // incoming. The image frame gets the same fill, stripe and
        // selection border, so a picture reads as the same kind of bubble.
        setTextBubble(holder, "text", msg.isOutgoing, isSelected)
        holder.text.setTextColor(theme.bubbleText)
        if (holder.imageFrame.visibility == View.VISIBLE) setImageBubble(holder, msg.isOutgoing, isSelected)
    }

    override fun getItemCount() = items.size + (if (hasMore) 1 else 0)

    /** Replaces the full item list, rebinding only rows that changed.
     *  [hasMore] controls whether a Load More row renders at position 0. */
    fun update(newItems: List<Message>, hasMore: Boolean = false, context: Context? = null) {
        if (context != null) {
            val t = ThemeHelper.getCurrentTheme(context)
            if (t != theme) {
                theme = t
                bubbleProtos.clear()
                themeGeneration++
                items = newItems
                this.hasMore = hasMore
                notifyDataSetChanged()
                return
            }
        }
        markNewAtBottom(items, newItems)
        val oldDisplay: List<Message?> = (if (this.hasMore) listOf<Message?>(null) else emptyList()) + items
        val newDisplay: List<Message?> = (if (hasMore) listOf<Message?>(null) else emptyList()) + newItems
        items = newItems
        this.hasMore = hasMore
        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = oldDisplay.size
            override fun getNewListSize() = newDisplay.size
            override fun areItemsTheSame(o: Int, n: Int): Boolean {
                val a = oldDisplay[o]
                val b = newDisplay[n]
                if (a == null || b == null) return a == null && b == null
                return a.id == b.id && a.isMms == b.isMms
            }
            override fun areContentsTheSame(o: Int, n: Int) = oldDisplay[o] == newDisplay[n]
        }, false).dispatchUpdatesTo(this)
    }

    /** Messages that slide in: new ones at the end of the list. Not on the
     *  first load, and not a real row taking over its "Sending" bubble
     *  (same text, already shown). */
    private val slideKeys = HashSet<Pair<Long, Boolean>>()

    private fun markNewAtBottom(old: List<Message>, new: List<Message>) {
        slideKeys.clear()
        if (old.isEmpty()) return
        val oldKeys = old.mapTo(HashSet()) { it.id to it.isMms }
        val pendingBodies = old.filter { it.id < 0 }.mapTo(HashSet()) { it.body.trim() }
        for (m in new.asReversed()) {
            if ((m.id to m.isMms) in oldKeys) break
            if (m.id >= 0 && m.isOutgoing && m.body.trim() in pendingBodies) continue
            slideKeys.add(m.id to m.isMms)
        }
    }

    /** Prepends an older batch of messages (from "Load More"), keeping
     *  whatever's already loaded. */
    fun prepend(olderItems: List<Message>, hasMore: Boolean) {
        update(olderItems + items, hasMore)
    }

    /** Highlights the item at this *adapter* position (position 0 means
     *  the Load More row, when present) — or clears the highlight if
     *  null. Repaints only the old and new rows. */
    fun setSelectedPosition(position: Int?) {
        val old = selectedPosition
        if (old == position) return
        selectedPosition = position
        // The scroll bar's thumb follows the selection.
        attachedTo?.invalidate()
        if (old != null && old < itemCount) notifyItemChanged(old, PAYLOAD_SELECTION)
        if (position != null && position < itemCount) notifyItemChanged(position, PAYLOAD_SELECTION)
    }

    fun hasLoadMoreRow(): Boolean = hasMore

    /** Real messages only — excludes the synthetic Load More row. */
    fun currentItems(): List<Message> = items
}

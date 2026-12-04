package com.mafaz.dialer

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.CallLog
import android.telecom.Call
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import kotlin.concurrent.thread

interface DragHost {
    val dragging: Boolean
    fun beginDrag(p: Person, x: Float, y: Float)
    fun dragTo(x: Float, y: Float)
    fun endDrag(drop: Boolean)
    fun onRowTapped(p: Person, row: View)
}

class ContactsPane(
    ctx: Context,
    private val host: DragHost,
    private val onDone: () -> Unit,
    private val onKeypad: () -> Unit,
    private val onSelect: (Person?) -> Unit = {},
    private val tray: Boolean = false,
    private val onOrder: () -> Unit = {}
) : LinearLayout(ctx) {

    private class Holder(val row: View, val av: AvatarView, val name: TextView, val sub: TextView)

    private val MP = ViewGroup.LayoutParams.MATCH_PARENT
    private val WC = ViewGroup.LayoutParams.WRAP_CONTENT
    private val ui = Handler(Looper.getMainLooper())
    private var recents: List<Person> = emptyList()
    private var frequent: List<Person> = emptyList()
    private var all: List<Person> = emptyList()
    private var favs: List<Person> = emptyList()
    private var favKeys: Set<String> = emptySet()
    private var favIds: Set<Long> = emptySet()
    private var defMap: Map<Long, String> = emptyMap()
    private var multiIds: Set<Long> = emptySet()
    private var shown: List<Person> = emptyList()
    private var tab = 0
    private var query = ""
    private var reversed = Ui.cfg(ctx).getBoolean("revlist", false)
    private var lastX = 0f
    private var lastY = 0f
    private var lastTapKey = ""
    private var lastTapTime = 0L
    private var selected: Person? = null

    private val activeCallBanner = LinearLayout(ctx)
    private val activeCallText = TextView(ctx)
    private val callListener: () -> Unit = { post { refreshActiveCallBanner() } }

    private val search = EditText(ctx)
    private val selBar = LinearLayout(ctx)
    private val selAv = AvatarView(ctx)
    private val selText = TextView(ctx)
    private val tabs = arrayOf(TextView(ctx), TextView(ctx), TextView(ctx))
    private val list = BottomStickyList(ctx)
    private val empty = TextView(ctx)
    private val listFrame = FrameLayout(ctx)

    private val adapter = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = convertView ?: newRow()
            bind(row.tag as Holder, shown[position])
            return row
        }
    }

    init {
        orientation = LinearLayout.VERTICAL
        isClickable = true
        background = Ui.round(Ui.bg(ctx), dp(18))
        setPadding(dp(8), dp(8), dp(8), dp(8))

        activeCallBanner.orientation = HORIZONTAL
        activeCallBanner.gravity = Gravity.CENTER_VERTICAL
        activeCallBanner.setPadding(dp(12), dp(9), dp(12), dp(9))
        activeCallBanner.background = Ui.round(Ui.withAlpha(Ui.accent(ctx), 0x30), dp(12))
        val callMark = TextView(ctx)
        callMark.text = "\u260E"
        callMark.textSize = 18f
        callMark.setTextColor(Ui.accent(ctx))
        activeCallBanner.addView(callMark, LinearLayout.LayoutParams(WC, WC))
        activeCallText.textSize = 13f
        activeCallText.setTextColor(Ui.text(ctx))
        activeCallText.setSingleLine()
        val callTextLp = LinearLayout.LayoutParams(0, WC, 1f)
        callTextLp.leftMargin = dp(10)
        activeCallBanner.addView(activeCallText, callTextLp)
        activeCallBanner.visibility = View.GONE
        activeCallBanner.setOnClickListener {
            if (CallManager.recoverableCall() != null) {
                try {
                    val callIntent = Intent(context, InCallActivity::class.java)
                    callIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    context.startActivity(callIntent)
                } catch (e: Exception) {
                    AppLog.w(context, "ContactsPane.openCall", e)
                }
            }
        }
        val callBannerLp = LinearLayout.LayoutParams(MP, WC)
        callBannerLp.bottomMargin = dp(8)
        addView(activeCallBanner, callBannerLp)
        refreshActiveCallBanner()

        search.hint = "Search contacts and recents"
        search.setSingleLine()
        search.textSize = 15f
        search.setTextColor(Ui.text(ctx))
        search.setHintTextColor(Ui.sub(ctx))
        search.background = Ui.round(Ui.card(ctx), dp(12))
        search.setPadding(dp(12), dp(8), dp(12), dp(8))
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString() ?: ""
                refresh()
                autoSelectTyped()
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        val head = LinearLayout(ctx)
        head.gravity = Gravity.CENTER_VERTICAL
        head.addView(search, LinearLayout.LayoutParams(0, WC, 1f))
        val kb = IconView(ctx, "keypad")
        kb.setOnClickListener { onKeypad() }
        val kbLp = LinearLayout.LayoutParams(dp(40), dp(40))
        kbLp.leftMargin = dp(6)
        head.addView(kb, kbLp)
        val sb = IconView(ctx, "sort")
        sb.setOnClickListener { toggleOrder() }
        val sbLp = LinearLayout.LayoutParams(dp(40), dp(40))
        sbLp.leftMargin = dp(6)
        head.addView(sb, sbLp)
        if (tray) {
            // no side column in tray mode, so settings live here
            val gear = IconView(ctx, "gear")
            gear.setOnClickListener {
                Actions.openSettings(context)
                onDone()
            }
            val gearLp = LinearLayout.LayoutParams(dp(40), dp(40))
            gearLp.leftMargin = dp(6)
            head.addView(gear, gearLp)
        }

        selBar.orientation = LinearLayout.HORIZONTAL
        selBar.gravity = Gravity.CENTER_VERTICAL
        selBar.setPadding(dp(8), dp(4), dp(4), dp(4))
        selBar.background = Ui.round(Ui.withAlpha(Ui.accent(ctx), 0x33), dp(10))
        selBar.visibility = View.GONE
        selBar.addView(selAv, LinearLayout.LayoutParams(dp(28), dp(28)))
        selText.textSize = 13f
        selText.setTextColor(Ui.text(ctx))
        selText.setSingleLine()
        val stLp = LinearLayout.LayoutParams(0, WC, 1f)
        stLp.leftMargin = dp(8)
        selBar.addView(selText, stLp)
        val clear = TextView(ctx)
        clear.text = "\u2715"
        clear.textSize = 16f
        clear.setTextColor(Ui.accent(ctx))
        clear.setPadding(dp(10), dp(4), dp(10), dp(4))
        clear.setOnClickListener { clearSelection() }
        selBar.addView(clear)
        // Keep the selected-contact indicator out of the vertical layout.
        // The selected row itself is highlighted, so showing a separate bar here
        // only shifts the contact list down and costs a row of visible space.


        val tabRow = LinearLayout(ctx)
        val labels = arrayOf("Frequent", "Recent", "Contacts")
        for (i in 0..2) {
            tabs[i].text = labels[i]
            tabs[i].gravity = Gravity.CENTER
            tabs[i].textSize = 14f
            tabs[i].setPadding(dp(4), dp(10), dp(4), dp(10))
            tabs[i].setOnClickListener { tab = i; refresh() }
            tabRow.addView(tabs[i], LinearLayout.LayoutParams(0, WC, 1f))
        }
        addView(tabRow, LinearLayout.LayoutParams(MP, WC))

        empty.setTextColor(Ui.sub(ctx))
        empty.gravity = Gravity.CENTER
        empty.setPadding(dp(8), dp(24), dp(8), dp(8))
        list.divider = null
        list.dividerHeight = 0
        list.setSelector(ColorDrawable(0x33FFFFFF))
        list.adapter = adapter
        list.emptyView = empty
        list.setOnItemClickListener { _, v, pos, _ ->
            if (pos in shown.indices) tapped(shown[pos], "l" + pos, v)
        }
        list.setOnItemLongClickListener { _, _, pos, _ ->
            if (pos in shown.indices) {
                list.parent.requestDisallowInterceptTouchEvent(true)
                host.beginDrag(shown[pos], lastX, lastY)
                true
            } else false
        }
        list.setOnTouchListener { _, e -> track(e) }
        listFrame.addView(list, FrameLayout.LayoutParams(MP, MP))
        listFrame.addView(empty, FrameLayout.LayoutParams(MP, WC))
        addView(listFrame, LinearLayout.LayoutParams(MP, 0, 1f))
        val headLp = LinearLayout.LayoutParams(MP, WC)
        headLp.topMargin = dp(6)
        addView(head, headLp)
        refresh()
        load()
    }

    private fun dp(v: Int) = Ui.dp(context, v)

    private fun refreshActiveCallBanner() {
        val call = CallManager.recoverableCall()
        if (call == null) {
            activeCallBanner.visibility = View.GONE
            return
        }
        val number = CallManager.numberOf(call)
        val who = Repo.lookup(context, number)?.name ?: if (number.isBlank()) "Unknown caller" else number
        val stateLabel = when (call.state) {
            Call.STATE_RINGING -> "Incoming call"
            Call.STATE_DIALING, Call.STATE_CONNECTING -> "Calling"
            Call.STATE_HOLDING -> "Return to call · on hold"
            else -> "Return to call"
        }
        activeCallText.text = "$stateLabel · $who  ›"
        activeCallBanner.contentDescription = "$stateLabel with $who. Open KOHA call screen."
        activeCallBanner.visibility = View.VISIBLE
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        CallManager.addListener(callListener)
        refreshActiveCallBanner()
    }

    override fun onDetachedFromWindow() {
        CallManager.removeListener(callListener)
        super.onDetachedFromWindow()
    }

    fun selectedPerson(): Person? = selected

    fun numberCount(contactId: Long): Int = all.count { it.contactId == contactId }

    fun reload() {
        load()
    }

    fun refreshList() {
        refresh()
    }

    private fun isSelected(p: Person): Boolean {
        val s = selected ?: return false
        return Store.key(s.number) == Store.key(p.number)
    }

    private fun select(p: Person) {
        selected = p
        selAv.bind(p.name, p.contactId)
        selText.text = p.name + "  \u00B7  now tap an icon"
        if (!tray) selBar.visibility = View.VISIBLE
        adapter.notifyDataSetChanged()
        onSelect(p)
    }

    // A typed number is selected straight away, so an action can be picked without tapping its row first.
    private fun autoSelectTyped() {
        val t = typedNumber(query.trim())
        if (t != null) {
            selected = t
            selAv.bind(t.name, null)
            selText.text = t.name + "  \u00B7  now tap an icon"
            if (!tray) selBar.visibility = View.VISIBLE
            adapter.notifyDataSetChanged()
            onSelect(t)
        } else if (selected?.label == "Typed number") {
            clearSelection()
        }
    }

    private fun clearSelection() {
        selected = null
        selBar.visibility = View.GONE
        adapter.notifyDataSetChanged()
        onSelect(null)
    }

    fun setQuery(q: String) {
        if (search.text.toString() != q) search.setText(q)
    }

    private fun toggleOrder() {
        reversed = !reversed
        Ui.cfg(context).edit().putBoolean("revlist", reversed).apply()
        refresh()
        onOrder()
    }

    private fun tapped(p: Person, tag: String, view: View?) {
        val now = SystemClock.uptimeMillis()
        if (tag == lastTapKey && now - lastTapTime < 350) {
            lastTapKey = ""
            doubleTap(p)
        } else {
            lastTapKey = tag
            lastTapTime = now
            select(p)
            if (view != null) host.onRowTapped(p, view)
        }
    }

    // A quick second tap that lands on the action bubble still counts as a double tap.
    fun recentTap(): Boolean = SystemClock.uptimeMillis() - lastTapTime < 350

    fun doubleTapSelected() {
        val s = selected ?: return
        doubleTap(s)
    }

    private fun isFav(p: Person): Boolean {
        val id = p.contactId
        return favKeys.contains(Store.key(p.number)) || (id != null && favIds.contains(id))
    }

    // Favourites first, then every other contact.
    private fun favFirst(): List<Person> {
        if (favs.isEmpty()) return all
        val out = ArrayList<Person>(favs)
        for (p in all) {
            if (favKeys.contains(Store.key(p.number))) continue
            out.add(p)
        }
        return out
    }

    private fun doubleTap(p: Person) {
        val id = Store.lastAction(context, p.number) ?: "call"
        Actions.run(context, id, p)
        onDone()
    }

    private fun track(e: MotionEvent): Boolean {
        lastX = e.rawX
        lastY = e.rawY
        if (!host.dragging) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> host.dragTo(e.rawX, e.rawY)
            MotionEvent.ACTION_UP -> host.endDrag(true)
            MotionEvent.ACTION_CANCEL -> host.endDrag(false)
        }
        return true
    }

    private fun newRow(): View {
        val av = AvatarView(context)
        val name = TextView(context)
        name.textSize = 16f
        name.setTypeface(null, Typeface.NORMAL)
        name.setSingleLine()
        val sub = TextView(context)
        sub.textSize = 12f
        sub.setSingleLine()
        val col = LinearLayout(context)
        col.orientation = LinearLayout.VERTICAL
        col.addView(name)
        col.addView(sub)
        val row = LinearLayout(context)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(8), dp(8), dp(8), dp(8))
        row.addView(av, LinearLayout.LayoutParams(dp(44), dp(44)))
        val lp = LinearLayout.LayoutParams(0, WC, 1f)
        lp.leftMargin = dp(12)
        row.addView(col, lp)
        row.tag = Holder(row, av, name, sub)
        return row
    }

    private fun bind(h: Holder, p: Person) {
        val c = context
        h.av.bind(p.name, p.contactId)
        val fs = when (Ui.cfg(c).getInt("fontsize", 1)) {
            0 -> 0.9f
            2 -> 1.15f
            else -> 1f
        }
        h.name.textSize = 16f * fs
        h.sub.textSize = 12f * fs
        h.row.setBackgroundColor(if (isSelected(p)) Ui.withAlpha(Ui.accent(c), 0x55) else 0)
        h.name.text = (if (isFav(p)) "\u2605 " else "") + p.name
        h.name.setTextColor(
            if (p.callType == CallLog.Calls.MISSED_TYPE) 0xFFE53935.toInt()
            else if (isSelected(p)) Ui.accent(c) else Ui.text(c)
        )
        val sb = StringBuilder()
        if (p.count > 0) {
            sb.append("\u2605 ").append(p.count).append(" calls  ")
            sb.append(typeIcon(p.callType)).append(' ').append(relTime(p.date))
        } else if (p.date > 0) {
            sb.append(typeIcon(p.callType)).append(' ').append(relTime(p.date))
            if (p.duration > 0) sb.append("  ").append(fmtDur(p.duration))
            if (p.name != p.number) sb.append("  ").append(p.number)
        } else {
            if (p.label == "Typed number") {
                sb.append("Typed number  \u00B7  tap for actions")
            } else {
                if (p.label.isNotEmpty()) sb.append(p.label).append("  \u00B7  ")
                sb.append(p.number)
            }
            val cid = p.contactId
            val def = if (cid != null) defMap[cid] else null
            if (cid != null && def != null && multiIds.contains(cid) && Store.key(def) == Store.key(p.number)) {
                sb.append("  \u00B7  default")
            }
        }
        val note = Store.note(c, p.number)
        if (note != null) sb.append("  \uD83D\uDCDD ").append(note)
        h.sub.text = sb.toString()
        h.sub.setTextColor(Ui.sub(c))
    }

    private fun typeIcon(t: Int): String = when (t) {
        1 -> "\u2199"
        2 -> "\u2197"
        3 -> "\u2716"
        5 -> "\u2298"
        else -> "\u2022"
    }

    private fun relTime(d: Long): String = DateUtils.getRelativeTimeSpanString(
        d, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE
    ).toString()

    private fun fmtDur(s: Long): String {
        val m = s / 60
        val r = s % 60
        return m.toString() + ":" + (if (r < 10) "0" else "") + r
    }

    private fun matches(p: Person, q: String): Boolean {
        val ql = q.trim().lowercase()
        if (ql.isEmpty()) return true
        if (p.name.lowercase().contains(ql)) return true
        if (p.number.replace(" ", "").contains(ql.replace(" ", ""))) return true
        val note = Store.note(context, p.number)
        if (note != null && note.lowercase().contains(ql)) return true
        val qd = ql.filter { it.isDigit() }
        if (qd.length == ql.length && T9.digits(p.name).contains(qd)) return true
        return false
    }

    // A number typed into the search box or keypad becomes a row of its own, so it can be
    // used for any action (SMS, WhatsApp, save to contacts, remind...) and not only dialled.
    private fun typedNumber(q: String): Person? {
        if (q.isEmpty()) return null
        if (!q.all { it.isDigit() || it == '+' || it == '*' || it == '#' || it == ' ' || it == '-' || it == '(' || it == ')' }) return null
        if (q.count { it.isDigit() } < 3) return null
        return Person(q, q, null, 0, 0L, 0L, 0, "Typed number")
    }

    private fun searchAll(q: String): List<Person> {
        val out = ArrayList<Person>()
        val seen = HashSet<String>()
        for (p in recents) {
            if (matches(p, q) && seen.add(Store.key(p.number))) out.add(p)
        }
        for (p in all) {
            if (matches(p, q) && seen.add(Store.key(p.number))) out.add(p)
        }
        for (p in favs) {
            if (matches(p, q) && seen.add(Store.key(p.number))) out.add(p)
        }
        return out
    }

    private fun refresh() {
        val accent = Ui.accent(context)
        for (i in 0..2) {
            tabs[i].setTextColor(if (i == tab) accent else Ui.sub(context))
            tabs[i].setTypeface(null, Typeface.NORMAL)
        }
        val q = query.trim()
        var data = if (q.isEmpty()) {
            when (tab) {
                0 -> frequent
                1 -> recents
                else -> favFirst()
            }
        } else searchAll(q)
        val typed = typedNumber(q)
        if (typed != null) data = listOf(typed) + data
        if (reversed) data = data.reversed()
        shown = data
        adapter.notifyDataSetChanged()
        list.isStackFromBottom = reversed
        list.sticky = reversed
        if (reversed && shown.isNotEmpty()) list.setSelection(shown.size - 1)
        empty.text = if (all.isEmpty() && recents.isEmpty())
            "Nothing to show. Allow contacts and call log permission in the app."
        else "No matches"
    }

    private fun buildFrequent(src: List<Person>): List<Person> {
        val counts = HashMap<String, Int>()
        val first = LinkedHashMap<String, Person>()
        for (p in src) {
            val k = Store.key(p.number).ifEmpty { p.number }
            counts[k] = (counts[k] ?: 0) + 1
            if (!first.containsKey(k)) first[k] = p
        }
        val top = first.entries.sortedByDescending { counts[it.key] ?: 0 }.take(4)
        val topKeys = HashSet<String>()
        val out = ArrayList<Person>()
        for (e in top) {
            topKeys.add(e.key)
            val n = counts[e.key] ?: 0
            out.add(if (n >= 2) e.value.copy(count = n) else e.value)
        }
        for ((k, p) in first) {
            if (!topKeys.contains(k)) out.add(p)
        }
        return out
    }

    fun switchTab(dir: Int) {
        tab = (tab + dir + 3) % 3
        refresh()
        listFrame.translationX = (dir * dp(48)).toFloat()
        listFrame.alpha = 0.3f
        listFrame.animate().translationX(0f).alpha(1f).setDuration(160).start()
    }

    // The favourites strip is gone (favourites now lead the Contacts tab); kept so swipes never defer to it.
    fun stripCanScroll(x: Float, y: Float, dx: Float): Boolean = false

    private fun applyData(r: List<Person>, a: List<Person>, f: List<Person>) {
        recents = r
        frequent = buildFrequent(r)
        all = a
        favs = f
        if (r.isEmpty() && a.isNotEmpty()) tab = 2
        favKeys = f.map { Store.key(it.number) }.toSet()
        favIds = f.mapNotNull { it.contactId }.toSet()
        defMap = Store.defaults(context)
        val counts = HashMap<Long, Int>()
        for (p in a) {
            val id = p.contactId
            if (id != null) counts[id] = (counts[id] ?: 0) + 1
        }
        multiIds = counts.filter { it.value > 1 }.keys
        refresh()
    }

    private fun load() {
        Repo.loadAll(context) { r, a, f -> applyData(r, a, f) }
    }
}

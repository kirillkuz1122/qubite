package online.qubiteapp.app.ink.model

import java.util.UUID

/**
 * Открытый лист, который правят сразу в нескольких местах. [mine] — то, что идёт на диск, а оттуда на сервер; [shown] — ещё и
 * то, что рядом только что нарисовал другой человек. Чужое отсюда никуда не пишется: его отправит он сам, и лист с сервера всё
 * расставит по местам. Поэтому потерянное сообщение ничего не портит.
 *
 * Лист с диска и свои правки идут навстречу друг другу. Каждая перемена на диске, сделанная не здесь, — новость со своим
 * номером: по номерам видно, что в пришедшем листе уже есть, а что ещё надо наложить поверх. Порядок проверен перебором
 * (SheetTest): что нарисовано, не пропадает, стёртое не возвращается, у всех в конце одно и то же.
 *
 * Живёт на главном потоке.
 */
class Sheet(content: Content, private var news: Long = 0) {
    /** Лист для диска. [added], [gone] и [look] (слои, бумага) — что здесь изменили с прошлого раза, [own] — на сервер тоже. */
    class Save(val content: Content, val added: Set<UUID>, val gone: Set<UUID>, val look: Boolean, val own: Boolean, val news: Long) {
        /** Какая новость лежала на диске, когда запись туда попала; null — ещё пишется. */
        var disk: Long? = null
    }
    private class Guest(val item: InkItem, val time: Long)

    var mine = content; private set
    /** Что на экране. Ластик меняет его на ходу, раньше самой правки. */
    var shown = content
    /** Нарисовано рядом; сервер об этом ещё не знает. */
    private val near = LinkedHashMap<UUID, Guest>()
    /** Стёрто рядом, а у нас и у сервера ещё есть. */
    private val wiped = HashMap<UUID, Long>()
    /** Стёрто здесь: предмет → есть ли он ещё у сервера. Чужой штрих могли стереть раньше, чем сервер о нём узнал. */
    private val rubbed = HashMap<UUID, Boolean>()
    private val added = HashSet<UUID>()
    private val gone = HashSet<UUID>()
    private var look = false
    private var own = false
    /** Есть что записать. */
    var dirty = false; private set
    private val saves = ArrayList<Save>()
    private var parted = false
    /** Лист сейчас пишется: новость с диска подождёт [done], иначе не понять, что было раньше. */
    val writing get() = saves.any { it.disk == null }
    private val here = HashSet<UUID>()
    private var counted: Content? = null
    private fun ids(): Set<UUID> { if (counted !== mine) { counted = mine; here.clear(); mine.items.mapTo(here) { it.id } }; return here }

    private fun show() {
        shown = if (near.isEmpty() && wiped.isEmpty()) mine
            else mine.with(mine.items.filter { it.id !in wiped } + near.values.map { it.item })
    }

    /** Своя правка того, что на экране: [new] — появилось, [lost] — стёрто. */
    fun edit(before: Content, after: Content, new: Set<UUID>, lost: Set<UUID>) {
        val known = ids()
        for (id in lost) rubbed[id] = id in known
        rubbed.keys -= new
        mine = when {
            mine === before -> after
            // Поменялся только порядок: расставить своё так же.
            new.isEmpty() && lost.isEmpty() && before.items !== after.items -> {
                val place = HashMap<UUID, Int>(after.items.size * 2); after.items.forEachIndexed { i, item -> place[item.id] = i }
                InkMerge.replay(mine, before, after).let { it.with(it.items.sortedBy { item -> place[item.id] ?: Int.MAX_VALUE }) }
            }
            else -> InkMerge.replay(mine, before, after)
        }
        shown = after
        near.keys -= lost; near.keys -= new; wiped.keys -= new
        added -= lost; added += new; gone -= new; gone += lost
        look = look || before.layers != after.layers || before.style != after.style
        own = true; dirty = true
    }

    /** Предметы узнали о себе новое (карточки Qubite): ID прежние, отменять нечего. */
    fun know(fresh: Map<UUID, InkItem>) {
        if (ids().any { it in fresh }) { mine = mine.with(mine.items.map { fresh[it.id] ?: it }); own = true; dirty = true }
        for ((id, guest) in near.entries.toList()) fresh[id]?.let { near[id] = Guest(it, guest.time) }
        show()
    }

    /** Рядом нарисовали [items] и стёрли [erased]. */
    fun live(items: List<InkItem>, erased: Set<UUID>, now: Long) {
        val known = ids()
        near.keys -= erased
        for (id in erased) if (id in known) wiped[id] = now
        for (item in items) {
            wiped -= item.id
            if (item.id !in rubbed && item.id !in known) near[item.id] = Guest(item, now)
        }
        show()
    }

    /** Лист на диске поменялся не отсюда: теперь там [content], это новость [number]. [known] — что лежало у сервера до неё. */
    fun receive(content: Content, number: Long, known: Set<UUID>) {
        if (number <= news) return
        // Записанное после этой новости в ней отсутствует, записанное раньше — уже внутри.
        val late = saves.filter { save -> save.disk.let { it == null || it >= number } }
        val new = HashSet(added); val lost = HashSet(gone)
        for (save in late.asReversed()) {
            val more = save.added - lost; val less = save.gone - new
            new += more; lost += less
        }
        val there = content.items.mapTo(HashSet()) { it.id }
        // Сервер уже согласился, что оно стёрто. Есть снова — значит, вернули нарочно: из истории листа на сайте.
        rubbed.entries.removeAll { (id, seen) -> seen && id !in known }
        mine = if (new.isEmpty() && lost.isEmpty() && rubbed.isEmpty() && !look && late.none { it.look }) content else InkMerge.over(mine, content, new, lost + rubbed.keys, look || late.any { it.look })
        if (late.isNotEmpty()) dirty = true
        for (id in rubbed.keys.filter { it in there }) { rubbed[id] = true; own = true; dirty = true }
        // Пока связи с соседом не было, он мог и передумать: верим только серверу.
        if (parted) { near.clear(); wiped.clear(); parted = false }
        near.keys -= there; wiped.keys.retainAll(there)
        news = number
        saves.removeAll { save -> save.disk.let { it != null && it <= number } }
        show()
    }

    /** Взять лист для записи на диск; потом — [done] или [failed]. */
    fun begin(): Save {
        val save = Save(mine, added.toSet(), gone.toSet(), look, own, news)
        saves += save
        added.clear(); gone.clear(); look = false; own = false; dirty = false
        return save
    }

    /** Записано; [disk] — последняя новость, которая к этому времени лежала на диске. */
    fun done(save: Save, disk: Long) {
        save.disk = disk
        saves.removeAll { one -> one.disk.let { it != null && it <= news } }
    }

    /** Записать не вышло: правки ждут следующего раза. */
    fun failed(save: Save) {
        saves -= save
        added += save.added - gone; gone += save.gone - added
        look = look || save.look; own = own || save.own; dirty = true
    }

    /** Связь с соседом пропала. */
    fun parted() { if (near.isNotEmpty() || wiped.isNotEmpty()) parted = true }

    /** Сосед давно что-то нарисовал или стёр, а сервер так и не подтвердил: поверить серверу. true — на экране стало иначе. */
    fun fade(now: Long): Boolean {
        val old = near.size + wiped.size
        near.values.removeAll { now - it.time > TRUST_MS }; wiped.values.removeAll { now - it > TRUST_MS }
        if (near.size + wiped.size == old) return false
        show()
        return true
    }

    companion object { const val TRUST_MS = 60_000L }
}

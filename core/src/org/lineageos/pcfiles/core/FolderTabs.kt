package org.lineageos.pcfiles.core

/** One tab: its history and the breadcrumb trail (the deepest folder visited below the current one). */
data class FolderTab(val id: Long, val history: History, val trail: String?) {
    val location: Location get() = history.current

    companion object {
        fun at(id: Long, location: Location) = FolderTab(id, History.start(location), location.folderPath)
    }
}

/** The tabs of a window, in order, the selected one and the recently closed ones. Values, never mutated. */
data class FolderTabs(val tabs: List<FolderTab>, val selectedId: Long, val closed: List<FolderTab> = emptyList()) {
    val selected: FolderTab get() = tabs.first { it.id == selectedId }
    val selectedOrNull: FolderTab? get() = tabs.firstOrNull { it.id == selectedId }
    private val selectedIndex: Int get() = tabs.indexOfFirst { it.id == selectedId }

    /** A new tab goes right after the selected one and is selected. */
    fun open(tab: FolderTab): FolderTabs {
        val at = selectedIndex + 1
        return copy(tabs = tabs.take(at) + tab + tabs.drop(at), selectedId = tab.id)
    }

    /** Closing the selected tab selects its right neighbour, or the left one at the end. */
    fun close(id: Long): FolderTabs {
        val index = tabs.indexOfFirst { it.id == id }
        if (index < 0) return this
        val remaining = tabs.filterNot { it.id == id }
        val keep = selectedId.takeIf { it != id }
        val neighbour = remaining.getOrNull(index.coerceAtMost(remaining.lastIndex))?.id
        return FolderTabs(remaining, keep ?: neighbour ?: NONE, (closed + tabs[index]).takeLast(MAX_CLOSED))
    }

    /** A tab from another window goes at [index] (clamped to the strip) and is selected. */
    fun insert(tab: FolderTab, index: Int): FolderTabs {
        val at = index.coerceIn(0, tabs.size)
        return copy(tabs = tabs.take(at) + tab + tabs.drop(at), selectedId = tab.id)
    }

    fun reopenClosed(newId: Long): FolderTabs? {
        val last = closed.lastOrNull() ?: return null
        return copy(closed = closed.dropLast(1)).open(last.copy(id = newId))
    }

    fun select(id: Long): FolderTabs = copy(selectedId = id.takeIf { has(it) } ?: selectedId)

    fun selectNext(): FolderTabs = selectBy(1)

    fun selectPrevious(): FolderTabs = selectBy(-1)

    /** Alt+1..8 pick that position, Alt+9 and beyond the last tab. */
    fun selectPosition(position: Int): FolderTabs =
        tabs.getOrNull(position.coerceAtMost(tabs.lastIndex))?.let { select(it.id) } ?: this

    fun move(id: Long, toIndex: Int): FolderTabs {
        val tab = tabs.firstOrNull { it.id == id } ?: return this
        val rest = tabs.filterNot { it.id == id }
        val at = toIndex.coerceIn(0, rest.size)
        return copy(tabs = rest.take(at) + tab + rest.drop(at))
    }

    fun update(id: Long, transform: (FolderTab) -> FolderTab): FolderTabs =
        copy(tabs = tabs.map { tab -> tab.takeUnless { it.id == id } ?: transform(tab) })

    fun navigate(id: Long, location: Location): FolderTabs = update(id) { tab ->
        val trail = location.folderPath?.let { Breadcrumbs.nextTrail(tab.trail, it) }
        tab.copy(history = tab.history.go(location), trail = trail)
    }

    fun back(id: Long): FolderTabs = step(id) { it.back() }

    fun forward(id: Long): FolderTabs = step(id) { it.forward() }

    private fun step(id: Long, move: (History) -> History?): FolderTabs = update(id) { tab ->
        val history = move(tab.history) ?: return@update tab
        val trail = history.current.folderPath?.let { Breadcrumbs.nextTrail(tab.trail, it) }
        tab.copy(history = history, trail = trail)
    }

    private fun selectBy(step: Int): FolderTabs {
        val index = selectedIndex
        if (index < 0) return this
        return select(tabs[Math.floorMod(index + step, tabs.size)].id)
    }

    private fun has(id: Long) = tabs.any { it.id == id }

    companion object {
        private const val NONE = -1L
        private const val MAX_CLOSED = 10

        fun of(tab: FolderTab) = FolderTabs(listOf(tab), tab.id)
    }
}

/** The open tabs as text, to bring them back on the next start. */
object TabSession {
    private const val SELECTED = "selected"
    private const val FOLDER = "folder"

    private val ENCODERS: Map<Class<out Location>, (Location) -> String> = mapOf(
        Location.Folder::class.java to { location -> "$FOLDER\t" + PercentCoding.encode((location as Location.Folder).path) },
        Location.Recent::class.java to { _ -> "recent" },
        Location.Trash::class.java to { _ -> "trash" },
    )

    private val DECODERS: Map<String, (String) -> Location?> = mapOf(
        FOLDER to { value -> PercentCoding.decode(value)?.let { Location.Folder(it) } },
        "recent" to { _ -> Location.Recent },
        "trash" to { _ -> Location.Trash },
    )

    fun encode(tabs: FolderTabs): String {
        val index = tabs.tabs.indexOfFirst { it.id == tabs.selectedId }
        val lines = tabs.tabs.map { ENCODERS.getValue(it.location.javaClass)(it.location) }
        return (listOf("$SELECTED\t$index") + lines).joinToString("\n")
    }

    fun decode(text: String, firstId: Long): FolderTabs? {
        val lines = text.lines().filter { it.isNotBlank() }
        val selected = lines.firstOrNull()?.takeIf { it.startsWith("$SELECTED\t") }
            ?.substringAfter('\t')?.toIntOrNull() ?: return null
        val locations = lines.drop(1).map { decodeLine(it) ?: return null }
        if (locations.isEmpty()) return null
        val tabs = locations.mapIndexed { index, location -> FolderTab.at(firstId + index, location) }
        return FolderTabs(tabs, tabs[selected.coerceIn(0, tabs.lastIndex)].id)
    }

    /** One location as text, to hand a tab to another window. */
    fun encodeLocation(location: Location): String = ENCODERS.getValue(location.javaClass)(location)

    fun decodeLocation(text: String): Location? = decodeLine(text)

    private const val BACK = "back"
    private const val CURRENT = "current"
    private const val FORWARD = "forward"
    private const val TRAIL = "trail"

    /** One tab with its back and forward history and its trail, to hand it to another window (a dragged tab). */
    fun encodeTab(tab: FolderTab): String {
        val history = tab.history
        val lines = history.backStack.map { "$BACK\t" + encodeLocation(it) } +
            listOf("$CURRENT\t" + encodeLocation(history.current)) +
            history.forwardStack.map { "$FORWARD\t" + encodeLocation(it) } +
            listOfNotNull(tab.trail?.let { "$TRAIL\t" + PercentCoding.encode(it) })
        return lines.joinToString("\n")
    }

    /** The tab [encodeTab] wrote, with id [id]; null when the text is not a tab. */
    fun decodeTab(text: String, id: Long): FolderTab? {
        val lines = text.lines().filter { it.isNotBlank() }.map { it.substringBefore('\t') to it.substringAfter('\t', "") }
        val locations = lines.filter { it.first != TRAIL }.map { (role, value) -> role to (decodeLine(value) ?: return null) }
        val current = locations.singleOrNull { it.first == CURRENT }?.second ?: return null
        val back = locations.takeWhile { it.first == BACK }.map { it.second }
        val forward = locations.dropWhile { it.first != CURRENT }.drop(1).filter { it.first == FORWARD }.map { it.second }
        val trail = lines.firstOrNull { it.first == TRAIL }?.let { PercentCoding.decode(it.second) } ?: current.folderPath
        return FolderTab(id, History(back, current, forward), trail)
    }

    private fun decodeLine(line: String): Location? =
        DECODERS[line.substringBefore('\t')]?.invoke(line.substringAfter('\t', ""))
}

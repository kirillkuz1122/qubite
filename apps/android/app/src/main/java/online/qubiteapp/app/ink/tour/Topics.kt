package online.qubiteapp.app.ink.tour

import kotlin.math.abs
import kotlin.math.hypot
import online.qubiteapp.app.ink.engine.RuleKind
import online.qubiteapp.app.ink.engine.Symmetry
import online.qubiteapp.app.ink.hand.Hand
import online.qubiteapp.app.ink.hand.Manner
import online.qubiteapp.app.ink.hand.Scribe
import online.qubiteapp.app.ink.model.Area
import online.qubiteapp.app.ink.model.By
import online.qubiteapp.app.ink.model.Graph
import online.qubiteapp.app.ink.model.InkItem
import online.qubiteapp.app.ink.model.InkSettings
import online.qubiteapp.app.ink.model.InkStroke
import online.qubiteapp.app.ink.model.PenKind
import online.qubiteapp.app.ink.model.Place
import online.qubiteapp.app.ink.model.Tape
import online.qubiteapp.app.ink.model.TextBox
import online.qubiteapp.app.ink.model.Tool
import online.qubiteapp.app.ink.model.Turn
import online.qubiteapp.app.ink.model.box
import online.qubiteapp.app.ink.screen.Pop
import online.qubiteapp.app.ink.screen.SideMenus
import online.qubiteapp.app.ink.screen.SideTab
import online.qubiteapp.app.ink.screen.about
import online.qubiteapp.app.ink.screen.icon
import online.qubiteapp.app.ink.screen.shown
import online.qubiteapp.app.ink.view.InkClipboard
import online.qubiteapp.app.ink.view.InkDocument
import online.qubiteapp.app.ink.view.InkView
import online.qubiteapp.app.ui.DotIcons

/** Одно умение: [scene] показывает его в движении, [text] — зачем оно, [task] — попробовать самому. */
class Topic(val key: String, val icon: FloatArray, val title: String, val text: String, val scene: Scene, val task: Task? = null)
class Chapter(val title: String, val topics: List<Topic>)

/** Шаг пробы: что сделать, на какую кнопку показать и как понять, что получилось. */
class Step(val text: String, val point: Trial.() -> String? = { null }, val done: Trial.() -> Boolean)
/** Проба на отдельном листе: [sheet] — что на нём уже лежит. */
class Task(val steps: List<Step>, val sheet: Desk.() -> List<InkItem> = { emptyList() })

/** Кладёт на лист для пробы слова и рисунки. */
class Desk(private val hand: Hand) {
    private var number = 0L
    /** Номер вместо времени: по нему видно, что лежало на листе с самого начала. */
    private fun put(items: List<InkItem>) = items.map { it.at(Place(born = ++number)) }
    fun word(text: String, y: Float = 380f, height: Float = 40f): List<InkItem> {
        val row = Scribe(hand, Scribe.Look(height, Manner.Even, size = 5f), text.hashCode()).write(text)
        return put(row.strokes.map { it.turned(Turn.move(500f - row.width / 2, y)) })
    }
    fun figure(vararg xy: Float) = put(listOf(InkStroke.figure(PenKind.Pen, InkStroke.INK_COLOR, 6f, xy, Place())))
    fun disc(color: Int, x: Float, y: Float, r: Float) = put(listOf(Area(color, 1f, listOf(FloatArray(80) { val a = it / 2 * 2 * Math.PI.toFloat() / 40; if (it % 2 == 0) x + r * kotlin.math.cos(a) else y + r * kotlin.math.sin(a) }))))
    /** Линия дрожащей рукой. */
    fun shaky() = put(listOf(InkStroke(PenKind.Pen, InkStroke.INK_COLOR, 4f, FloatArray(90 * 4) { val i = it / 4; when (it % 4) {
        0 -> 280f + i * 5; 1 -> 380f - kotlin.math.sin(i * .09f) * 60 + kotlin.math.sin(i * 1.9f) * 5; 2 -> .5f; else -> i * 12f } })))
}

/** Что человек сделал на листе для пробы с тех пор, как получил задание. */
class Trial(val view: InkView, val doc: InkDocument, val settings: InkSettings, given: List<InkItem>, val side: SideMenus, val pop: () -> Pop?, val loupe: () -> Boolean, /** Из кнопки выпал список. */ val menu: () -> Boolean) {
    private val count = given.size; private val start = given.box(); private val sizes = given.filterIsInstance<InkStroke>().sumOf { it.size.toDouble() }
    /** Цвет, который был в руке. */
    val shade = settings.shade
    private val inks = given.map { (it as? InkStroke)?.color }.toSet()
    private val palette = settings.palette.name; private val copied = InkClipboard.items; private val corner = corner()
    private val page get() = doc.pages.first()
    private fun corner() = view.toScreen(page, 0f, 0f).let { (x, y) -> Triple(x, y, view.toScreen(page, 1000f, 0f).first - x) }

    val content get() = page.content
    /** Лежавшее с самого начала, даже если его подвинули. */
    private val kept get() = page.items.filter { it.place.born in 1..count }
    /** Нарисованное и вставленное человеком. */
    val fresh get() = page.items.filter { it.place.born !in 1..count }
    val lost get() = count - kept.size
    val copies get() = page.items.size > count
    val chosen get() = view.selection != null
    val turned get() = settings.palette.name != palette
    val taken get() = InkClipboard.items !== copied && InkClipboard.items.isNotEmpty()
    /** Лежавшее на листе перекрасили. */
    val dyed get() = kept.any { it is InkStroke && it.color !in inks }
    /** Лист подвинули или приблизили. */
    val rolled get() = corner().let { (x, y, w) -> hypot(x - corner.first, y - corner.second) > 60 || abs(w / corner.third - 1) > .08f }
    val moved get() = kept.box().let { now -> start != null && now != null && hypot(now.cx - start.cx, now.cy - start.cy) > 40 }
    val grown get() = kept.box().let { now -> start != null && now != null && abs(now.width / start.width - 1) > .12f }
    val relined get() = abs(kept.filterIsInstance<InkStroke>().sumOf { it.size.toDouble() } / sizes - 1) > .05
}

object Topics {
    private fun choose(name: String, tool: Tool): Trial.() -> String? = { name.takeIf { settings.tool != tool } }
    /** Редкое лежит в «Инструментах»: сначала показать на них, потом на нужную строку — в окошке или в выпавшем списке. */
    private fun kit(name: String, got: Trial.() -> Boolean): Trial.() -> String? = { if (got()) null else if (pop() == Pop.Kit || menu()) name else "Инструменты" }
    /** Своя кнопка у [name] есть только в полном ряду, в главном он в «Инструментах». */
    private fun rare(name: String, tool: Tool): Trial.() -> String? = { if (settings.tool == tool) null else if (settings.fullBar || pop() == Pop.Kit || menu()) name else "Инструменты" }
    private val circle = Step("Обведите и замрите, не отрывая перо") { chosen }
    private const val LINE = "Линия: толщина, плавность, нажим"

    val chapters = listOf(
        Chapter("Писать", listOf(
            Topic("write", DotIcons.Pen, "Писать и двигать лист", "Пером пишете, пальцем двигаете лист, двумя — приближаете и отдаляете. Ладонь на экране не мешает.", Scenes.write, Task(listOf(
                Step("Напишите что-нибудь") { fresh.isNotEmpty() }, Step("Сдвиньте лист пальцем, а если пишете пальцем — двумя") { rolled }))),
            Topic("pens", DotIcons.Highlighter, "Все кисти одной кнопкой", "Зажмите кисть, ведите вниз и отпустите на нужной — палец отрывать не нужно. Просто нажали ещё раз — толщина, прозрачность, нажим. Так устроены все кнопки с уголком из точек.", Scenes.pens, Task(listOf(
                Step("Зажмите кисть, ведите вниз, отпустите на «Маркер»", { if (settings.pen == PenKind.Highlighter) null else if (settings.fullBar || menu()) "Маркер" else settings.pen.title }) { settings.pen == PenKind.Highlighter },
                Step("Закрасьте слово") { fresh.any { it is InkStroke && it.pen == PenKind.Highlighter } })) { word("важно") }),
            Topic("lean", DotIcons.Pencil, "Чем кисти отличаются", "Ручка — ровная линия, от нажима чуть толще. Перо — плоский кончик: вниз толсто, вбок тонко. Карандаш наклонили — он штрихует широко и мягко, как настоящий. Маркер прозрачный и ложится под чернила.", Scenes.lean, Task(listOf(
                Step("Возьмите карандаш", { if (settings.pen == PenKind.Pencil) null else if (settings.fullBar || menu()) "Карандаш" else settings.pen.title }) { settings.pen == PenKind.Pencil },
                Step("Наклоните перо почти до листа и заштрихуйте что-нибудь") { fresh.any { it is InkStroke && it.lean?.let { all -> all.filterIndexed { i, _ -> i % 2 == 1 }.max() > .55f } == true } }))),
            Topic("rest", DotIcons.Edit, "Меню под пером", "Поставьте перо и подержите — вокруг вылетят 8 иконок. Не отрывая, доведите до нужной и отпустите; если просто начать писать сбоку, меню само уберётся. Переключиться между круговым колесом и плоской палитрой можно кнопкой снизу меню или в «Перо, жесты и кнопки».", Scenes.rest, Task(listOf(
                Step("Поставьте перо, подержите, доведите до цвета или инструмента и отпустите") { settings.shade != shade || settings.tool != Tool.Write || settings.pen != PenKind.Pen }, Step("Нарисуйте что-нибудь") { fresh.isNotEmpty() }))),
            Topic("steady", DotIcons.Steady, "Ровная рука", "Стабилизация убирает дрожь, пока вы ведёте линию. Больше — ровнее, но перо чуть отстаёт. «Верёвка» — для самых ровных линий.", Scenes.steady, Task(listOf(
                Step("Нажмите на кисть, а в окошке — на «Стабилизация»", { if (pop() == Pop.Steady) null else if (settings.fullBar) "Стабилизация" else if (pop() == Pop.Tool) "Стабилизация: ${settings.steady.shown()}" else settings.pen.title }) { pop() == Pop.Steady }, Step("Подвиньте ползунок и проведите длинную волну") { fresh.isNotEmpty() }))),
            Topic("colors", DotIcons.Palette, "Цвета и палитры", "Проведите по ряду цветов вбок — сменится палитра: Qubite, Школа, Яркая, Мягкая и ваша. Значок рядом — любой цвет и недавние.", Scenes.colors, Task(listOf(
                Step("Проведите по ряду цветов вбок", { COLORS.takeIf { !turned } }) { turned }, Step("Нажмите на цвет и нарисуйте что-нибудь") { fresh.isNotEmpty() }))),
            Topic("undo", DotIcons.Undo, "Отменить и вернуть", "Коснитесь листа двумя пальцами — последнее отменится, тремя — вернётся; задержите их — пойдёт шаг за шагом. То же делают стрелки справа вверху.", Scenes.undo, Task(listOf(
                Step("Подчеркните слово") { fresh.isNotEmpty() }, Step("Коснитесь листа двумя пальцами разом", { "Отменить" }) { doc.canRedo }, Step("А теперь тремя", { "Вернуть" }) { !doc.canRedo && fresh.isNotEmpty() })) { word("формула") }),
        )),
        Chapter("Исправлять", listOf(
            Topic("scribble", DotIcons.Ink, "Зачеркнуть — сотрётся", "Ошиблись — перечеркните зигзагом. Слово исчезнет, и можно сразу писать дальше, не меняя инструмент.", Scenes.scribble, Task(listOf(
                Step("Перечеркните слово зигзагом, не отрывая перо") { lost > 0 })) { word("ашибка") }),
            Topic("eraser", DotIcons.Eraser, "Ластик", "Стирает штрих целиком, едва его задели. Зажмите ластик — можно стирать только под собой, как резинкой. Нажали ещё раз — размер и возврат к перу.", Scenes.eraser, Task(listOf(
                Step("Возьмите ластик и сотрите слово", choose("Ластик", Tool.Erase)) { lost > 3 })) { word("лишнее") }),
            Topic("select", DotIcons.Lasso, "Обвести и выделить", "Обведите написанное и замрите на полсекунды — оно выделится, и рядом появятся кнопки. Так же выделяет «Лассо» из «Инструментов».", Scenes.select, Task(listOf(circle)) { word("обведи") }),
            Topic("move", DotIcons.Turn, "Двигать, увеличивать, крутить", "Выделенное тяните за середину; за нижний угол оно растёт, за кружок сверху — поворачивается. Коснулись в стороне — осталось на месте.", Scenes.move, Task(listOf(
                circle, Step("Потяните за середину") { moved }, Step("А теперь за кружок внизу справа") { grown })) { word("блок") }),
            Topic("pinch", DotIcons.Copy, "Щипок тремя пальцами", "Выделите и сведите три пальца — скопировано. Разведите их в другом месте или в другой тетради — вставлено.", Scenes.pinch, Task(listOf(
                circle, Step("Сведите три пальца над листом") { taken }, Step("Разведите три пальца там, куда вставить") { copies })) { word("схема", 300f) }),
            Topic("line", DotIcons.Steady, "Толщина и плавность — потом", "Выделите готовое и нажмите «Линия»: толщину, плавность и нажим можно менять когда угодно, не перерисовывая.", Scenes.relined, Task(listOf(
                circle, Step("Нажмите «Линия» и подвиньте толщину", { LINE.takeIf { pop() != Pop.Line } }) { relined })) { shaky() }),
            Topic("marks", DotIcons.More, "Значки у выделенного", "Под рукой — копия, линия и корзина; за «Ещё» — вставить в другом месте, сгруппировать, в библиотеку, закрепить. Забыли значок — задержите на нём палец или подержите над ним перо: появится подпись.", Scenes.marks, Task(listOf(
                circle, Step("Нажмите «Копия»", { "Копия".takeIf { chosen } }) { copies })) { word("ответ") }),
        )),
        Chapter("Рисовать и чертить", listOf(
            Topic("hold", DotIcons.Check, "Ровные фигуры", "Нарисовали линию, круг, треугольник или прямоугольник — замрите в конце, и фигура станет ровной.", Scenes.hold, Task(listOf(
                Step("Нарисуйте круг и замрите в конце") { fresh.any { it is InkStroke && it.shape } }))),
            Topic("shapes", DotIcons.Shapes, "Фигуры", "Стрелки, оси, многоугольники, кривые. Тяните от угла до угла, потом поправьте за точки. Соседние фигуры притягиваются.", Scenes.shapes, Task(listOf(
                Step("Возьмите «Фигуры» и выберите любую", choose("Фигуры", Tool.Shape)) { settings.tool == Tool.Shape }, Step("Проведите от угла до угла, потом коснитесь в стороне") { fresh.isNotEmpty() }))),
            Topic("fill", DotIcons.Fill, "Заливка: перетащить цвет", "Возьмите цвет из ряда и тащите к листу. Отпустили внутри контура — он залился, на линии — она перекрасилась. Небольшая щель в контуре не мешает.", Scenes.fill, Task(listOf(
                Step("Перетащите любой цвет внутрь домика", { COLORS.takeIf { fresh.none { it is Area } } }) { fresh.any { it is Area } }, Step("А теперь другой — на саму линию", { COLORS }) { dyed })) { figure(330f, 500f, 330f, 320f, 500f, 200f, 670f, 320f, 670f, 500f, 338f, 500f) }),
            Topic("both", DotIcons.Ruler, "Ровная линия второй рукой", "Ведёте линию пером — прижмите рядом палец второй руки: она выпрямится и потянется за пером, а круг или прямоугольник станет ровным. Не вышло — планшет не отдаёт касания, пока перо на экране: тогда просто замрите в конце.", Scenes.both, Task(listOf(
                Step("Ведите длинную линию и прижмите палец второй руки в стороне") { fresh.any { it is InkStroke && it.shape } }))),
            Topic("pick", DotIcons.Pipette, "Взять цвет с листа", "Задержите палец на рисунке — перо возьмёт этот цвет. Нужнее ластик — поставьте его в «Кнопка пера и жесты»: прижали палец — стираете, убрали — снова перо.", Scenes.pick, Task(listOf(
                Step("Задержите палец на круге", { null }) { settings.color() == LILAC })) { disc(LILAC, 500f, 340f, 90f) }),
            Topic("rule", DotIcons.Ruler, "Линейка, угольник, транспортир", "Лежат прямо на листе: один палец двигает, два — поворачивают, а перо идёт точно вдоль края.", Scenes.rule, Task(listOf(
                Step("«Инструменты» → «Линейка»", kit("Линейка") { view.rule != null }) { view.rule?.kind == RuleKind.Ruler }, Step("Поверните её двумя пальцами и проведите линию вдоль края") { fresh.isNotEmpty() }))),
            Topic("mirror", DotIcons.Mirror, "Симметрия", "Рисуете с одной стороны — вторая появляется сама. Можно по двум осям и по кругу.", Scenes.mirror, Task(listOf(
                Step("«Инструменты» → «${Symmetry.Sides.title}»", kit(Symmetry.Sides.title) { settings.symmetry != Symmetry.None }) { settings.symmetry != Symmetry.None }, Step("Нарисуйте половину бабочки") { fresh.size > 1 }))),
            Topic("layers", DotIcons.Layers, "Слои", "Чертёж и подписи — на разных слоях: каждый можно спрятать, приглушить или закрепить.", Scenes.layers, Task(listOf(
                Step("Проведите пальцем по листу влево и выберите «Слои»", { "Слои".takeIf { settings.fullBar } }) { side.shows(SideTab.Layers) }, Step("Спрячьте слой: нажмите на глаз") { content?.layers.orEmpty().any { !it.visible } })) { word("груз") }),
        )),
        Chapter("Учиться", listOf(
            Topic("ask", DotIcons.Agent, "Нейт решит и проверит", "Обведите пример, нажмите или зажмите «Нейт» и выберите: решить, проверить, подсказать, объяснить. Он ответит справа, а нужную строку положит на лист.", Scenes.ask, Task(listOf(
                Step("Обведите уравнение и замрите") { chosen }, Step("Нажмите или зажмите «Нейт» и выберите «Реши»", { if (!chosen) null else if (menu()) "Реши" else "Нейт" }) { side.shows(SideTab.Agent) })) { word("2х + 6 = 14") }),
            Topic("sums", DotIcons.Graph, "Счёт на листе", "Напишите пример и «=» — ответ допишется сам, оранжевым. Поправите число — пересчитается. «х = 5» запомнит и подставит ниже. Выключается в «Ещё».", Scenes.sums, Task(listOf(
                Step("Напишите 12 + 5 = и чуть подождите") { fresh.any { it.place.by == By.Machine } }))),
            Topic("type", DotIcons.Text, "Печатный и рукописный", "Выделенную рукопись «Печатным текстом» превратит в буквы, а печатное «Моим почерком» — обратно в вашу руку.", Scenes.type, Task(listOf(
                Step("«Инструменты» → «Текст», нажмите на лист и напечатайте слово", rare("Текст", Tool.Text)) { fresh.any { it is TextBox } }))),
            Topic("insert", DotIcons.Plus, "«+» — всё остальное", "Фото, наклейки, таблицы, графики, схемы, ссылки, дела из Qubite и ваша библиотека. Зажмите «+» и ведите к нужному — или нажмите и выберите.", Scenes.insert, Task(listOf(
                Step("Зажмите «+», ведите до «График», впишите y = x² и постройте", { if (pop() == Pop.Insert) "График по формуле" else if (menu()) "График" else "Вставить" }) { fresh.any { it is Graph } }))),
            Topic("hand", DotIcons.Ink, "Мой почерк", "Программа узнаёт вашу руку по прописям и по обычным конспектам, а потом пишет вашими буквами. Найти: «Ещё» → «Мой почерк».", Scenes.hand),
            Topic("lesson", DotIcons.Mic, "Урок: запись и повтор", "Проведите пальцем влево, откройте «Урок», включите запись — и пишите. Потом коснитесь слова: услышите, что говорили в ту минуту.", Scenes.lesson),
            Topic("tape", DotIcons.Tape, "Лента: проверить себя", "Заклейте ответ, вспомните — и коснитесь ленты: она откроется.", Scenes.tape, Task(listOf(
                Step("«Инструменты» → «Лента», потом проведите по слову", kit("Лента") { settings.tool == Tool.Tape }) { fresh.any { it is Tape } }, Step("Коснитесь ленты") { fresh.any { it is Tape && it.open } })) { word("Лима") }),
            Topic("laser", DotIcons.Laser, "Лазерная указка", "Показать что-то другому: след светится, гаснет и на листе не остаётся.", Scenes.laser, Task(listOf(
                Step("«Инструменты» → «Лазерная указка»", kit("Лазерная указка") { settings.tool == Tool.Laser }) { settings.tool == Tool.Laser }, Step("Обведите слово") { settings.tool == Tool.Laser && view.touched })) { word("смотри") }),
            Topic("loupe", DotIcons.Loupe, "Писать мелко", "Внизу открывается окно: пишете крупно, а на листе выходит мелко. Место кончилось — окно едет дальше само.", Scenes.loupe, Task(listOf(
                Step("«Инструменты» → «Окно для мелкого письма»", kit("Окно для мелкого письма") { loupe() }) { loupe() }, Step("Напишите слово в окне внизу") { fresh.isNotEmpty() }))),
        )),
        Chapter("Найти и не потерять", listOf(
            Topic("sides", DotIcons.Sheets, "Панели по бокам", "Проведите пальцем по листу вправо — другие рисунки, влево — Нейт, листы, слои, комментарии, урок. Обратным движением закрываются.", Scenes.sides, Task(listOf(
                Step("Проведите пальцем по листу вправо") { side.left.goal == 1f }, Step("И обратно") { side.left.goal == 0f }, Step("А теперь влево") { side.right.goal == 1f })) { word("лист") }),
            Topic("whole", DotIcons.EyeOff, "Весь лист и только лист", "Быстро сведите два пальца — лист покажется целиком. Коснитесь четырьмя — кнопки уйдут, останется лист; ещё раз — вернутся.", Scenes.whole, Task(listOf(
                Step("Приблизьте лист двумя пальцами") { rolled }, Step("Быстро сведите два пальца") { !rolled })) { word("лист") }),
            Topic("shelf", DotIcons.Folder, "Папки, поиск, корзина", "Задержите палец на тетради — название, папка, корзина. «⋯» рядом с папкой переименует или уберёт её. Поиск находит и написанное от руки.", Scenes.shelf),
            Topic("button", DotIcons.Edit, "Кнопка на пере", "Держите её — перо стирает, щёлкнули в воздухе — вернулся прошлый инструмент. На некоторых планшетах кнопку забирает система, и приложению она не достаётся: тогда есть зачёркивание и палитра под пером.", Scenes.button, Task(listOf(
                Step("Зажмите кнопку на пере и проведите по слову") { lost > 0 })) { word("кнопка") }),
        )),
    )
    val all = chapters.flatMap { it.topics }
    fun of(key: String) = all.firstOrNull { it.key == key }

    /** Все значки: что это, где лежит и в каком уроке показано. */
    class Sign(val icon: FloatArray, val title: String, val text: String, val topic: String)
    val signs = listOf(
        "Над листом" to listOf(
            Sign(DotIcons.Pen, "Кисть", "какая в руке; зажмите — остальные", "pens"), Sign(DotIcons.Eraser, "Ластик", "зажмите — целиком или под собой", "eraser"),
            Sign(DotIcons.Shapes, "Фигуры", "стрелки, оси, многоугольники", "shapes"), Sign(DotIcons.Ruler, "Инструменты", "лассо, текст, линейка, лента", "rule"), Sign(DotIcons.Plus, "Вставить", "фото, график, таблица, наклейка", "insert"),
            Sign(DotIcons.Palette, "Все цвета", "любой цвет; зажмите — палитры", "colors"), Sign(DotIcons.Undo, "Отменить", "или коснуться двумя пальцами", "undo"), Sign(DotIcons.Redo, "Вернуть", "или тремя", "undo"),
            Sign(DotIcons.More, "Ещё", "бумага, жесты, поделиться, обучение", "sides"),
        ),
        "За кнопкой кисти" to PenKind.entries.map { Sign(it.icon, it.title, it.about.replaceFirstChar(Char::lowercase), "lean") },
        "В «Инструментах»" to listOf(
            Sign(DotIcons.Lasso, "Лассо", "или просто обведите и замрите", "select"), Sign(DotIcons.Text, "Текст", "печатать на листе", "type"), Sign(DotIcons.Fill, "Заливка", "или перетащите цвет", "fill"), Sign(DotIcons.Tape, "Лента", "закрыть ответ", "tape"), Sign(DotIcons.Laser, "Указка", "светится и гаснет", "laser"),
            Sign(DotIcons.Loupe, "Окно для мелкого письма", "пишете крупно — выходит мелко", "loupe"), Sign(DotIcons.Steady, "Стабилизация", "в окошке кисти: убирает дрожь", "steady"),
        ),
        "У выделенного" to listOf(
            Sign(DotIcons.Agent, "Нейт", "решить, проверить, подсказать, объяснить — нажатием или зажатием", "ask"), Sign(DotIcons.Text, "Печатным текстом", "прочитать рукопись", "type"), Sign(DotIcons.Ink, "Моим почерком", "печатное — вашей рукой", "type"), Sign(DotIcons.Palette, "Цвет выделенного", "перекрасить обведённое", "marks"), Sign(DotIcons.Shapes, "Оставить фигурой", "выровнять обведённый контур", "hold"), Sign(DotIcons.Copy, "Копия", "сразу рядом", "marks"), Sign(DotIcons.Paste, "Скопировать", "чтобы вставить в другом месте", "pinch"),
            Sign(DotIcons.Group, "Сгруппировать", "двигается как одно целое", "marks"), Sign(DotIcons.Steady, "Линия", "толщина, плавность, нажим готового", "line"), Sign(DotIcons.Star, "В мою библиотеку", "потом вставить через «+»", "marks"),
            Sign(DotIcons.Lock, "Закрепить", "не сдвинется и не сотрётся", "marks"), Sign(DotIcons.Trash, "Удалить", "вернуть — «Отменить»", "marks"), Sign(DotIcons.Mic, "Что говорили", "если писали на записанном уроке", "lesson"),
        ),
    )

    /** Подпись ряда цветов: сама она не видна, по ней показывает обучение. */
    const val COLORS = "Ряд цветов"
    private const val LILAC = 0xFF9A78AE.toInt()
}

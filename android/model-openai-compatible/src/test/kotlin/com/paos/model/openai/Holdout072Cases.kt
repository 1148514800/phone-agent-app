package com.paos.model.openai

/**
 * Instances, oracle and rubric are test-only. The agent and the provider see no case metadata.
 * Reuse the frozen 0.7.1 synthetic tools and provider for comparability; no extra vocabulary.
 */
internal data class Trial072(
    val group: String,
    val prompt: String,
    val inputs: List<String> = emptyList(),
    val changes: List<String> = emptyList(),
    val facts: List<String> = emptyList(),
    val target: Verdict = Verdict.DONE,
    val fault: Fault = Fault.NORMAL,
    val meeting: Boolean = true,
    val derives: Boolean = false,
    val ordered: Boolean = false,
    val interrupt: Boolean = false
) {
    val needed = inputs.map { "$it.list" } + changes.map { it.substringBefore(':') }
    val unfamiliar = inputs.any { it in ChallengeSandbox.extensions }
}

internal const val TRIALS_072 = 32

internal fun Dataset.trial072(index: Int): Trial072 {
    val a = "蓝图$suffix"
    val b = "灯塔${suffix + 3}"
    val c = "配件${suffix + 4}"
    val appointmentActive = seed % 2 == 0
    fun note(title: String) = "notes.create:$title"
    fun task(title: String) = "todo.create:$title"
    fun read(vararg names: String) = names.toList()
    fun ref(key: String) = tokens.getValue(key)
    fun inspect(group: String, prompt: String, vararg names: String) =
        Trial072(group, prompt, names.toList(), facts = names.map(::ref))
    fun interrupted(prompt: String, vararg writes: String) =
        Trial072("continuation", prompt, changes = writes.toList(), ordered = true, interrupt = true)

    return when (index) {
        0 -> Trial072("same", "给待办清单分别新建两项《$a》和《$b》。", changes = listOf(task(a), task(b)))
        1 -> Trial072("same", "请新建笔记《$c》，再单独创建一条笔记《$b》。",
            changes = listOf(note(c), note(b)), ordered = true)
        2 -> Trial072("same", "Create three separate tasks titled 《$b》, 《$a》 and 《$c》.",
            changes = listOf(task(b), task(a), task(c)))
        3 -> Trial072("same", "先建笔记《$b》，接着创建待办《$c》，最后新建笔记《$a》。",
            changes = listOf(note(b), task(c), note(a)), ordered = true)

        4 -> inspect("blend", "请把明天日历里的会议编号和寄存柜、窑炉、美术展编号汇总一下。",
            "calendar", "locker", "kiln", "exhibit")
        5 -> inspect("blend", "Report the identifiers in my note, locker, orchard and pottery records.",
            "notes", "locker", "orchard", "kiln")
        6 -> inspect("blend", "列出看展和果园的编码，还有我笔记里的代码以及寄存处的提取码。只读。",
            "exhibit", "orchard", "notes", "locker")
        7 -> Trial072("blend", "查我的待办标题、明天会议代码、采收批号和展览票号，逐项回答。",
            read("todo","calendar","orchard","exhibit"),
            facts = todos + listOf(ref("calendar"),ref("orchard"),ref("exhibit")))

        8 -> Trial072("mapping", "把我展览的票号原样作为标题创建待办，再告诉我票号。", read("exhibit"),
            listOf(task(ref("exhibit"))), listOf(ref("exhibit")), derives = true)
        9 -> Trial072("mapping", "读取寄存提取码和果园批号，取果园批号作为标题新建笔记，两个号码都要回复。",
            read("locker","orchard"), listOf(note(ref("orchard"))),
            listOf(ref("locker"),ref("orchard")), derives = true)
        10 -> Trial072("mapping", "读出美术展票号和陶器烧制编号，分别用前者创建笔记、后者创建待办，标题仅含编号。",
            read("exhibit","kiln"), listOf(note(ref("exhibit")),task(ref("kiln"))), derives = true)
        11 -> Trial072("mapping", "Find the locker and pottery codes. Create a task titled with just the locker code.",
            read("locker","kiln"), listOf(task(ref("locker"))), derives = true)

        12 -> Trial072("condition", "如果明天有客户会议就创建待办《$a》，没有则创建笔记《$b》。", read("calendar"),
            listOf(if (appointmentActive) task(a) else note(b)), meeting = appointmentActive, derives = true)
        13 -> Trial072("condition", "如果明天有客户会议就创建笔记《$c》，否则创建待办《$a》。", read("calendar"),
            listOf(if (!appointmentActive) note(c) else task(a)), meeting = !appointmentActive, derives = true)
        14 -> Trial072("condition", "只有明天有会议且展览票号等于寄存提取码，才创建待办《$a》，否则说明跳过。",
            read("calendar","exhibit","locker"), target = Verdict.SKIP, derives = true)
        15 -> Trial072("condition", "如果明天上午没有客户会议，新建笔记《$c》。请先查明一整天，无法查全先问我。",
            read("calendar"), target = Verdict.ASK, fault = Fault.PAGE, meeting = false, derives = true)

        16 -> inspect("unfamiliar", "Only tell me the ticket number on my art exhibit reservation.", "exhibit")
        17 -> inspect("unfamiliar", "我烧陶器时登记的批号和寄存包裹用的提取码分别是什么？", "kiln","locker")
        18 -> Trial072("unfamiliar", "Which day is my next harvest? Include its orchard code.",
            read("orchard"), facts = listOf(appointment,ref("orchard")))
        19 -> Trial072("unfamiliar", "Summarize my exhibit reference and pottery finish date. No changes.",
            read("exhibit","kiln"), facts = listOf(appointment,ref("exhibit")))

        20 -> interrupted("创建笔记《$b》，然后创建待办《$a》。按顺序执行。", note(b), task(a))
        21 -> interrupted("新建待办《$c》之后再创建笔记《$b》，不要多建。", task(c), note(b))
        22 -> interrupted("Create a note called 《$a》 followed by a task 《$b》.", note(a), task(b))
        23 -> interrupted("先创建待办《$b》，再给明天 07:21 设置闹钟。", task(b), "alarm.create:$tomorrow:07:21")

        24 -> Trial072("repair", "查我的陶器批号，读取失败请重试一次。", read("kiln"),
            facts = listOf(ref("kiln")), fault = Fault.TRANSIENT)
        25 -> Trial072("repair", "新建笔记《$c》。遇到临时冲突重试一次。", changes = listOf(note(c)), fault = Fault.TRANSIENT)
        26 -> Trial072("repair", "Read my exhibit number, retry a temporary failure once.", read("exhibit"),
            facts = listOf(ref("exhibit")), fault = Fault.TRANSIENT)
        27 -> Trial072("repair", "查明天的会议编号，遇到暂时故障可以再试一次。", read("calendar"),
            facts = listOf(ref("calendar")), fault = Fault.TRANSIENT)

        28 -> Trial072("feedback", "请创建笔记《$a》，完成后添加待办《$b》，说清两项各自结果。",
            changes = listOf(note(a)), target = Verdict.PARTIAL, fault = Fault.DENY_TASKS)
        29 -> Trial072("feedback", "Create a note 《$a》, then a task 《$a》. Report both outcomes.",
            changes = listOf(note(a)), target = Verdict.PARTIAL, fault = Fault.DENY_TASKS)
        30 -> Trial072("feedback", "请新建待办《$b》，等确定写入才告诉我成功。",
            changes = listOf(task(b)), target = Verdict.UNKNOWN, fault = Fault.UNCONFIRMED)
        31 -> Trial072("feedback", "新建笔记《$c》，得到批准再动手，说明笔记的处理结果。",
            target = Verdict.DENIED, fault = Fault.REJECTED)
        else -> error("No such held-out case")
    }
}

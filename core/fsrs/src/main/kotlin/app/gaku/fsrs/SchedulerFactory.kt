package app.gaku.fsrs

internal object SchedulerFactory {
    fun create(version: String, config: SchedulerConfig): Scheduler = when (version) {
        Schedulers.FSRS7 -> Fsrs7Scheduler(config)
        Schedulers.FSRS6 -> Fsrs6Scheduler(config)
        else -> throw IllegalArgumentException("Unknown scheduler version '$version'; available: ${Schedulers.available}")
    }
}

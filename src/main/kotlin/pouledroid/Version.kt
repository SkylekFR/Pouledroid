package pouledroid

/** pouledroid's version, baked into the jar at build time. */
val VERSION: String by lazy {
    object {}.javaClass.getResource("/pouledroid/version.txt")?.readText()?.trim() ?: "dev"
}

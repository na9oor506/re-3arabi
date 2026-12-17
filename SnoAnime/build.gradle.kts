version = 2

cloudstream {
    language = "ar"
    status = 1
    tvTypes = listOf("Anime", "AnimeMovie", "OVA")
    authors = listOf("na9oor506")
    description = "SnoAnime (snoanime.net) provider for Anime series, movies, and OVA with burned-in Arabic subtitles"
}

android {
    namespace = "com.lagradost.cloudstream3.snoanime"
}

dependencies {
    testImplementation(kotlin("test"))
    testImplementation("org.json:json:20240303")
}

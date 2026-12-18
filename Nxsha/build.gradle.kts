plugins {
    kotlin("android")
}

cloudstream {
    // Ngôn ngữ chính của plugin
    language = "vi"
    // Mô tả hiển thị trong danh sách plugin
    description = "Nxsha.space - Movies, TV & Anime with TMDB Catalog, Multiple Subtitles & Sniffer"
    // Tên tác giả
    authors = listOf("silentmist3590")
    // Trạng thái plugin (1 = Hoạt động)
    status = 1
    // Phiên bản plugin
    version = 1
    // Các loại nội dung hỗ trợ
    tvTypes = listOf("Movie", "TvSeries", "Anime")
    // Icon hiển thị trong app
    iconUrl = "https://nxsha.space/LogoTextHigh.png"
}

dependencies {
    // Thư viện parse HTML
    implementation("org.jsoup:jsoup:1.18.1")
    // Thư viện xử lý bất đồng bộ (Coroutines)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
    // Thư viện để parse JSON từ TMDB Proxy (Cần thiết cho Provider tôi đã viết)
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.15.2")
}

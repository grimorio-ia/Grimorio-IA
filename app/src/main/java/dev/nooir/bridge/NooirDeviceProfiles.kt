package dev.nooir.bridge

/**
 * E-reader export presets. IDs "X3" and "X4" remain unchanged so existing
 * background jobs and saved settings continue working.
 *
 * Formats describe export compatibility, not network-upload support.
 * In particular, a Kindle receives EPUB using Send to Kindle, NOT the
 * XTEink-local file transfer protocol.
 *
 * Dimensions and format guidance adapted from MangaPoint's public device
 * profiles (MIT); firmware support can change and needs testing on hardware.
 */
data class NooirDeviceProfile(
    val id: String,
    val name: String,
    val width: Int,
    val height: Int,
    val autoFormat: ExportFormat,
    val formats: Set<ExportFormat>,
    val xteinkWifi: Boolean,
    val note: String = "",
    val grayscaleOnly: Boolean = false,
    val colorWidth: Int? = null,
    val colorHeight: Int? = null,
) {
    fun accepts(format: ExportFormat): Boolean =
        format == ExportFormat.AUTO || format in formats
}

object NooirDeviceProfiles {
    private val xteink =
        setOf(ExportFormat.XTC, ExportFormat.XTCH, ExportFormat.EPUB, ExportFormat.EPUB2, ExportFormat.CBZ)
    private val crosspointFormats = setOf(ExportFormat.XTC, ExportFormat.XTCH, ExportFormat.EPUB, ExportFormat.EPUB2)

    // Stock firmware compatibility is not yet qualified for these models.
    // Generic local EPUB export is offered without a reader compatibility claim.
    private fun unverifiedStock(id: String, name: String, width: Int, height: Int) =
        NooirDeviceProfile(
            id,
            name,
            width,
            height,
            ExportFormat.EPUB,
            setOf(ExportFormat.EPUB, ExportFormat.EPUB2),
            false,
            "Stock firmware compatibility is unverified. Generic EPUB export only; check your reader's supported formats before transfer. CrossPoint requires compatible installed firmware.",
        )

    private val archive = setOf(ExportFormat.EPUB, ExportFormat.EPUB2, ExportFormat.CBZ)
    private val kindle = setOf(ExportFormat.EPUB, ExportFormat.EPUB2)

    private fun bigme(
        id: String,
        name: String,
        width: Int,
        height: Int,
        colorWidth: Int? = null,
        colorHeight: Int? = null,
    ) = NooirDeviceProfile(
        id, "Bigme " + name, width, height, ExportFormat.CBZ, archive, false,
        grayscaleOnly = colorWidth == null,
        colorWidth = colorWidth,
        colorHeight = colorHeight,
    )

    // Preserve the old X3/X4 resolution and XTCH Auto behaviour.
    val builtins: List<NooirDeviceProfile> = listOf(
        NooirDeviceProfile("X4", "XTEink X4", 480, 800, ExportFormat.XTCH, xteink, true),
        NooirDeviceProfile("X3", "XTEink X3", 528, 792, ExportFormat.XTCH, xteink, true),
        NooirDeviceProfile(
            "X4_PRO",
            "XTEink X4 Pro",
            480,
            800,
            ExportFormat.XTCH,
            xteink,
            true,
            "Local Wi-Fi transfer requires compatible custom firmware; stock support varies.",
        ),
        unverifiedStock("X4_CLASSIC", "XTEink X4 Classic", 480, 800),
        NooirDeviceProfile(
            "BOOX_GO6",
            "BOOX Go 6",
            1072,
            1448,
            ExportFormat.CBZ,
            archive,
            false,
            "Use BOOXDrop or USB; direct XTEink Wi-Fi upload is not supported.",
        ),
        NooirDeviceProfile("BOOX_PALMA", "BOOX Palma", 824, 1648, ExportFormat.CBZ, archive, false),
        NooirDeviceProfile("BOOX_PALMA2", "BOOX Palma 2", 824, 1648, ExportFormat.CBZ, archive, false),
        NooirDeviceProfile(
            "BOOX_PALMA2_PRO",
            "BOOX Palma 2 Pro",
            824,
            1648,
            ExportFormat.CBZ,
            archive,
            false,
            "Native monochrome grid; color display resolution 412 × 824. Retain original colors for color comics.",
        ),
        NooirDeviceProfile("BOOX_PAGE", "BOOX Page", 1264, 1680, ExportFormat.CBZ, archive, false),
        NooirDeviceProfile("BOOX_LEAF", "BOOX Leaf", 1264, 1680, ExportFormat.CBZ, archive, false),
        NooirDeviceProfile(
            "BOOX_GO_COLOR7",
            "BOOX Go Color 7",
            1264,
            1680,
            ExportFormat.CBZ,
            archive,
            false,
            "Native monochrome grid; color display resolution 632 × 840. Retain original colors for color comics.",
        ),
        NooirDeviceProfile(
            "BOOX_GO_COLOR7_GEN2",
            "BOOX Go Color 7 (Gen II)",
            1264,
            1680,
            ExportFormat.CBZ,
            archive,
            false,
            "Native monochrome grid; color display resolution 632 × 840.",
        ),
        NooirDeviceProfile(
            "BOOX_PICCO",
            "BOOX Picco",
            480,
            800,
            ExportFormat.EPUB,
            setOf(ExportFormat.EPUB, ExportFormat.EPUB2),
            false,
            "235 PPI. EPUB export only; fixed-layout/image-heavy EPUB needs hardware verification. Transfer using BOOX Tiles or USB.",
        ),
        unverifiedStock("SEEED_STICKY", "Seeed reTerminal Sticky", 480, 800),
        unverifiedStock("M5_PAPERMONO", "M5Stack PaperMono", 480, 800),
        unverifiedStock("METALIO_EINK4", "Metalio E-Ink 4", 480, 800),
        unverifiedStock("EEGO_A4", "EEGOREAD A4", 552, 768),
        unverifiedStock("ONEPAGE", "OnePage Reader (ESP32-C61)", 480, 800),
        NooirDeviceProfile(
            "KINDLE_PW12",
            "Kindle Paperwhite (12th gen)",
            1264,
            1680,
            ExportFormat.EPUB,
            kindle,
            false,
            "Send EPUB using Send to Kindle; not by copying EPUB over USB.",
        ),
        NooirDeviceProfile(
            "KINDLE_PW11",
            "Kindle Paperwhite (11th gen)",
            1236,
            1648,
            ExportFormat.EPUB,
            kindle,
            false,
            "Send EPUB using Send to Kindle; not by copying EPUB over USB.",
        ),
        NooirDeviceProfile(
            "KINDLE_11",
            "Kindle (11th gen)",
            1072,
            1448,
            ExportFormat.EPUB,
            kindle,
            false,
            "Send EPUB using Send to Kindle; not by copying EPUB over USB.",
        ),
        NooirDeviceProfile("KOBO_CLARA_BW", "Kobo Clara BW", 1072, 1448, ExportFormat.CBZ, archive, false),
        NooirDeviceProfile("KOBO_LIBRA_2", "Kobo Libra 2", 1264, 1680, ExportFormat.CBZ, archive, false),
        NooirDeviceProfile("KOBO_LIBRA_COLOUR", "Kobo Libra Colour", 1264, 1680, ExportFormat.CBZ, archive, false),
        NooirDeviceProfile(
            "POCKETBOOK_VERSE_PRO",
            "PocketBook Verse Pro",
            1072,
            1448,
            ExportFormat.CBZ,
            archive,
            false,
        ),
        bigme("BIGME_READ", "Read", 758, 1024),
        bigme("BIGME_B6_BW_212", "B6 P&B (212 ppi)", 758, 1024),
        bigme("BIGME_B6_BW_300", "B6 P&B (300 ppi)", 1072, 1448),
        bigme("BIGME_B6_COLOR", "B6 Color (2/32 e 4/64 GB)", 1072, 1448, 536, 724),
        bigme("BIGME_B6_PRO_COLOR", "B6 Pro Color", 1072, 1448, 536, 724),
        bigme("BIGME_B751", "B751", 1264, 1680),
        bigme("BIGME_B751C", "B751C", 1264, 1680, 632, 840),
        bigme("BIGME_B751CS", "B751CS", 1264, 1680, 632, 840),
        bigme("BIGME_B7", "B7 Color", 1264, 1680, 632, 840),
        bigme("BIGME_B7_PRO", "B7 Pro Color", 1264, 1680, 632, 840),
        bigme("BIGME_B7_PRO_BW", "B7 Pro P&B", 1264, 1680),
        bigme("BIGME_S6", "S6 P&B", 1404, 1872),
        bigme("BIGME_S6_LITE", "S6 Lite P&B", 1404, 1872),
        bigme("BIGME_S6_COLOR", "S6 Color (Kaleido Plus)", 1404, 1872, 468, 624),
        bigme("BIGME_S6_COLOR_LITE", "S6 Color Lite (Kaleido Plus)", 1404, 1872, 468, 624),
        bigme("BIGME_S6_COLOR_PLUS", "S6 Color+ (Kaleido 3)", 1404, 1872, 702, 936),
        bigme("BIGME_GALY", "Galy", 1440, 1920, 1440, 1920),
        bigme("BIGME_INKNOTE_S", "inkNote S", 1404, 1872),
        bigme("BIGME_INKNOTE_COLOR", "inkNote Color (Kaleido Plus)", 1404, 1872, 702, 936),
        bigme("BIGME_INKNOTE_COLOR_PLUS", "inkNote Color+", 1860, 2480, 930, 1240),
        bigme("BIGME_INKNOTE_COLOR_LITE", "inkNote Color+ Lite", 1860, 2480, 930, 1240),
        bigme("BIGME_INKNOTEX_COLOR", "inkNote X Color", 1860, 2480, 930, 1240),
        bigme("BIGME_S6_COLOR_PLUS_LITE", "S6 Color+ Lite (Kaleido 3)", 1404, 1872, 702, 936),
        bigme("BIGME_B10_COLOR", "B10 Color", 1860, 2480, 930, 1240),
        // The model tables in Bigme's B1051 user manual identify each screen by SKU and memory.
        bigme("BIGME_B1051", "B1051 P&B (300 ppi)", 1860, 2480),
        bigme("BIGME_B1051_LITE", "B1051 Lite P&B (227 ppi)", 1404, 1872),
        bigme("BIGME_B1051C", "B1051C", 1860, 2480, 930, 1240),
        bigme("BIGME_B1051C_LITE", "B1051C Lite", 1860, 2480, 930, 1240),
        bigme("BIGME_B1051C_PRO", "B1051C Pro", 1860, 2480, 930, 1240),
    )

    // Keep stock and existing IDs unchanged. Only explicitly supported models
    // may opt in to a different firmware profile; queued jobs retain that ID.
    // Canonical hardware IDs map to the exact previously persisted firmware IDs.
    private val firmwareIds = mapOf(
        "BOOX_PICCO" to "BOOX_PICCO:CROSSPOINT",
        "X4_CLASSIC" to "X4_CLASSIC_CP",
        "SEEED_STICKY" to "SEEED_STICKY_CP",
        "M5_PAPERMONO" to "M5_PAPERMONO_CP",
        "METALIO_EINK4" to "METALIO_EINK4_CP",
        "EEGO_A4" to "EEGO_A4_CP",
        "ONEPAGE" to "ONEPAGE_CP",
    )
    private val hardwareIds = firmwareIds.entries.associate { (hardware, firmware) -> firmware to hardware }

    fun supportsFirmwareChoice(id: String): Boolean = stockId(id) in firmwareIds
    fun stockId(id: String): String = hardwareIds[id] ?: id
    fun isCrossPoint(id: String): Boolean = id in hardwareIds
    fun crossPointId(id: String): String =
        requireNotNull(firmwareIds[stockId(id)]) { "CrossPoint profile is not qualified for this model" }

    fun transferHint(id: String): String {
        val profile = forId(id)
        return when {
            profile.xteinkWifi -> "Direct Wi-Fi: compatible CrossPoint / Folio Nooir file transfer server required. Open File Transfer on the reader and connect to the same trusted network."
            id == "BOOX_PICCO" -> "Stock Picco: save EPUB, then import with BOOX Tiles (booxtiles.com) or copy using a supported USB/SD card method."
            id.startsWith("BOOX_") -> "Save the book, then use BOOXDrop on the reader where supported, or copy via USB."
            id.startsWith(
                "KINDLE_",
            ) -> "Save EPUB, then use Send to Kindle (amazon.com/sendtokindle). EPUB is not copied directly over USB."
            id.startsWith(
                "KOBO_",
            ) || id.startsWith(
                "POCKETBOOK_",
            ) -> "Save the book, then copy via USB or use your reader's supported file-transfer method."
            else -> "Save the book and transfer using your reader's supported USB, SD card or wireless method."
        }
    }

    private const val CUSTOM_PREFIX = "CUSTOM:"
    private val customPattern = Regex("^CUSTOM:([0-9]{2,4})x([0-9]{2,4})$")

    /** Keep large custom pages bounded to prevent runaway Android bitmap use. */
    fun custom(width: Int, height: Int): String {
        require(
            width in 64..4096 && height in 64..4096 &&
                width.toLong() * height <= 6_000_000L,
        ) {
            "Custom size must have 64–4096 px edges and no more than 6 million pixels"
        }
        return "$CUSTOM_PREFIX${width}x$height"
    }

    fun isCustom(id: String) = id.startsWith(CUSTOM_PREFIX)

    fun forId(id: String): NooirDeviceProfile {
        builtins.firstOrNull { it.id == id }?.let { return it }
        if (isCrossPoint(id)) {
            val base = forId(stockId(id))
            return base.copy(
                id = id,
                autoFormat = ExportFormat.XTCH,
                formats = crosspointFormats,
                xteinkWifi = true,
                note = "Experimental CrossPoint firmware profile. XTC/XTCH and direct Wi-Fi require compatible installed firmware; physical-reader validation pending.",
            )
        }
        val match = customPattern.matchEntire(id)
            ?: throw IllegalArgumentException("Unknown reader preset: $id")
        val width = match.groupValues[1].toInt()
        val height = match.groupValues[2].toInt()
        custom(width, height) // Validate untrusted settings / WorkManager data.
        return NooirDeviceProfile(
            id,
            "Custom ($width × $height)",
            width,
            height,
            ExportFormat.CBZ,
            archive,
            false,
            "Format compatibility is unverified. Save to your phone and transfer using a compatible method.",
        )
    }
}

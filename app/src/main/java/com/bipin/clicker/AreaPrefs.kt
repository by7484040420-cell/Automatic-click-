package com.bipin.clicker

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persisted Pickup/Drop rules (A = Accept, R = Reject), custom localities/folders,
 * pickup special keywords, and Max pickup KM.
 *
 * SPEED DESIGN:
 * Every rule, alias, pincode set, and word-boundary Regex is pre-compiled into
 * an immutable [CompiledRules] snapshot whenever settings change.
 * The hot accept path NEVER touches SharedPreferences, JSON, or Regex compilation.
 */
object AreaPrefs {

    const val ALL_MARKER = "__ALL__"

    enum class Decision { ACCEPT, REJECT, NON_MATCH }

    data class MatchResult(val decision: Decision, val reason: String)

    private const val PREFS_NAME = "clicker_area_prefs"
    private const val KEY_PICKUP_JSON = "pickup_selections_json"
    private const val KEY_DROP_JSON = "drop_selections_json"
    private const val KEY_REJECT_PICKUP_JSON = "reject_pickup_selections_json"
    private const val KEY_REJECT_DROP_JSON = "reject_drop_selections_json"
    private const val KEY_CUSTOM_JSON = "custom_localities_json"
    private const val KEY_PAUSED = "is_paused"
    private const val KEY_PICKUP_KEYWORDS = "pickup_keywords"
    private const val KEY_MAX_PICKUP_KM = "max_pickup_km"
    private const val KEY_ALLOW_MISSING_KM = "allow_pickup_when_km_missing"
    private const val KEY_BUBBLE_MANUAL_OFF = "bubble_manually_off"
    private const val KEY_ORDERS_ACCEPTED_COUNT = "orders_accepted_count"

    // Pre-compiled regexes (zero allocation inside hot scan)
    private val DIST_TOKEN_RE = Regex(
        "(\\d+(?:[.,]\\d+)?)\\s*(kms?|kilometers?|meters?|mtrs?|m)\\b",
        RegexOption.IGNORE_CASE
    )
    private val METER_QUAL_RE = Regex("^\\s*(?:away|from\\s+you|\\))", RegexOption.IGNORE_CASE)
    private val TOTAL_TRIP_TAG_RE = Regex("\\b(?:total|trip|fare|est(?:imated)?|overall)\\b", RegexOption.IGNORE_CASE)
    private val NON_PICKUP_DIST_TAG_RE = Regex(
        "\\b(?:drop(?:[\\s-]*off)?|destination|deliver(?:y)?|total|trip|fare|est(?:imated)?|overall)\\b",
        RegexOption.IGNORE_CASE
    )
    private val ACCEPT_IN_RE = Regex("accept\\s*in\\s*\\d*\\s*s?", RegexOption.IGNORE_CASE)
    private val KM_HEADER_RE = Regex(
        "(?:\\(\\s*)?\\d+(?:[.,]\\d+)?\\s*(?:(?:kms?|kilometers?|meters?|mtrs?)(?:\\s*away|\\s*from\\s*you)?\\b|m(?:\\s*away|\\s*from\\s*you|\\s*\\)))(?:\\s*\\))?",
        RegexOption.IGNORE_CASE
    )
    private val STANDALONE_KM_RE = Regex(
        "^(?:\\(\\s*)?\\d+(?:[.,]\\d+)?\\s*(?:kms?|kilometers?|meters?|mtrs?|m)(?:\\s*away|\\s*from\\s*you)?(?:\\s*\\))?$",
        RegexOption.IGNORE_CASE
    )
    private val LINE_SPLIT_RE = Regex("\\s*\\|\\s*|\\n+")
    private val PICKUP_LABEL_RE = Regex("\\bpick[\\s-]*up\\b", RegexOption.IGNORE_CASE)
    private val DROP_LABEL_RE = Regex("\\bdrop(?:[\\s-]*off)?\\b", RegexOption.IGNORE_CASE)
    private val PIN_LINE_RE = Regex(
        "(?<![0-9])\\d{6}(?![0-9])|,\\s*india\\b|\\b(?:gurugram|gurgaon|new delhi|delhi|noida|greater noida|faridabad|ghaziabad|haryana|uttar pradesh)\\b",
        RegexOption.IGNORE_CASE
    )
    private val FARE_ONLY_RE = Regex("^(?:\\u20B9|rs\\.?|inr)\\s*\\d+", RegexOption.IGNORE_CASE)
    private val GREATER_NOIDA_RE = Regex("greater[\\s\\-]*noida|gr\\.?\\s*noida")
    private val SECTOR_SPLIT_RE = Regex("^(.+?)\\s+(sector\\s+[a-z0-9]+)$")
    private val SEC_ABBREV_RE = Regex("^sector\\s+([a-z0-9-]+)$")
    private val PHASE_ABBREV_RE = Regex("^(.+?)\\s+phase\\s+([a-z0-9]+)$")
    private val GENERIC_LOCALITY_RE = Regex("^(?:sector|sec|phase|block|pocket|stage|part)\\s*[a-z0-9-]+$")
    private val PIN_RE = Regex("(?<![0-9])(110\\d{3})(?![0-9])")
    private val NON_ALNUM_RE = Regex("[^a-z0-9]+")
    private val WORD_SPLIT_RE = Regex("[\\s\\-]+")

    private const val ZONE_PREFIX = "delhi - "

    private val CITY_ALIASES: Map<String, List<String>> = mapOf(
        "gurugram" to listOf("gurugram", "gurgaon", "ggn"),
        "delhi" to listOf("delhi", "new delhi", "ncr"),
        "greater noida" to listOf("greater noida", "gr. noida", "gr noida", "greaternoida"),
        "noida" to listOf("noida", "new okhla", "noida extension"),
        "ghaziabad" to listOf("ghaziabad", "gzb"),
        "faridabad" to listOf("faridabad", "fbd"),
        "sonipat" to listOf("sonipat", "sonepat"),
        "bahadurgarh" to listOf("bahadurgarh", "bahadurgadh"),
        "meerut" to listOf("meerut", "merath"),
    )

    private val CITY_PIN_PREFIXES: Map<String, Regex> = mapOf(
        "delhi" to Regex("(?<![0-9])110\\d{3}(?![0-9])"),
        "gurugram" to Regex("(?<![0-9])122\\d{3}(?![0-9])"),
        "greater noida" to Regex("(?<![0-9])20131\\d(?![0-9])"),
        "noida" to Regex("(?<![0-9])20130\\d(?![0-9])"),
        "faridabad" to Regex("(?<![0-9])121\\d{3}(?![0-9])"),
        "ghaziabad" to Regex("(?<![0-9])2010\\d{2}(?![0-9])"),
        "sonipat" to Regex("(?<![0-9])131\\d{3}(?![0-9])"),
        "bahadurgarh" to Regex("(?<![0-9])12450\\d(?![0-9])"),
        "meerut" to Regex("(?<![0-9])250\\d{3}(?![0-9])"),
    )

    private val WORD_CACHE = java.util.concurrent.ConcurrentHashMap<String, Regex>()

    // Pre-compiled immutable rule representation (rebuilt only on settings change)
    private class CompiledLocality(
        val label: String,
        val norm: String,
        val isGeneric: Boolean,
        val regexes: List<Regex>,
        val sectorPair: Pair<Regex, List<Regex>>?
    )

    private class CompiledCityRule(
        val cityNorm: String,
        val isCustomFolder: Boolean,
        val isZone: Boolean,
        val targetCityNorm: String,
        val matchAll: Boolean,
        val aliasRegexes: List<Regex>,
        val pinRegex: Regex?,
        val zonePins: Set<String>,
        val zoneAllRegexes: List<Regex>,
        val localities: List<CompiledLocality>
    )

    private class CompiledKeyword(
        val label: String,
        val regex: Regex,
        val compact: String
    )

    private class CompiledRules(
        val version: Long,
        val pickupAccept: List<CompiledCityRule>,
        val dropAccept: List<CompiledCityRule>,
        val pickupReject: List<CompiledCityRule>,
        val dropReject: List<CompiledCityRule>,
        val pickupKeywords: List<CompiledKeyword>,
        val maxPickupKm: Float,
        val hasPickupRestriction: Boolean,
        val hasDropAccept: Boolean
    )

    private class OrderSplit(val pickup: String, val drop: String, val confident: Boolean)

    @Volatile var settingsVersion: Long = 1L
        private set

    @Volatile private var isPausedCache: Boolean? = null
    @Volatile private var pickupCache: Map<String, Set<String>>? = null
    @Volatile private var dropCache: Map<String, Set<String>>? = null
    @Volatile private var rejectPickupCache: Map<String, Set<String>>? = null
    @Volatile private var rejectDropCache: Map<String, Set<String>>? = null
    @Volatile private var pickupKeywordsCache: List<String>? = null
    @Volatile private var maxPickupKmCache: Float? = null
    @Volatile private var allowMissingKmCache: Boolean? = null
    @Volatile private var ordersAcceptedCache: Int? = null
    @Volatile private var customLocalitiesCache: Map<String, List<String>>? = null
    @Volatile private var verifiedCityKeysNormCache: Set<String>? = null
    @Volatile private var zoneNamesCache: Map<String, List<String>>? = null
    @Volatile private var zonePinsCache: Map<String, Set<String>>? = null
    @Volatile private var compiledRulesCache: CompiledRules? = null

    private fun bumpSettingsVersion() {
        settingsVersion++
        compiledRulesCache = null
    }

    private fun copySelections(src: Map<String, Set<String>>): Map<String, Set<String>> {
        val out = LinkedHashMap<String, Set<String>>(src.size)
        src.forEach { (k, v) -> out[k] = v.toSet() }
        return out
    }

    // ---------- Pause / resume ----------

    fun setPaused(context: Context, paused: Boolean) {
        isPausedCache = paused
        prefs(context).edit().putBoolean(KEY_PAUSED, paused).apply()
    }

    fun isPaused(context: Context): Boolean =
        isPausedCache ?: prefs(context).getBoolean(KEY_PAUSED, true).also { isPausedCache = it }

    fun setBubbleManuallyOff(context: Context, manualOff: Boolean) {
        prefs(context).edit().putBoolean(KEY_BUBBLE_MANUAL_OFF, manualOff).apply()
    }

    fun isBubbleManuallyOff(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BUBBLE_MANUAL_OFF, false)

    fun getOrdersAcceptedCount(context: Context): Int =
        ordersAcceptedCache ?: prefs(context).getInt(KEY_ORDERS_ACCEPTED_COUNT, 0)
            .also { ordersAcceptedCache = it }

    fun incrementOrdersAcceptedCount(context: Context): Int {
        val next = getOrdersAcceptedCount(context) + 1
        ordersAcceptedCache = next
        prefs(context).edit().putInt(KEY_ORDERS_ACCEPTED_COUNT, next).apply()
        return next
    }

    // ---------- Pickup / Drop selections (A = Accept, R = Reject) ----------

    fun getPickupSelections(context: Context): Map<String, Set<String>> =
        pickupCache ?: readSelections(context, KEY_PICKUP_JSON).also { pickupCache = it }

    fun setPickupSelections(context: Context, selections: Map<String, Set<String>>) {
        writeSelections(context, KEY_PICKUP_JSON, selections)
        pickupCache = copySelections(selections)
        bumpSettingsVersion()
    }

    fun getDropSelections(context: Context): Map<String, Set<String>> =
        dropCache ?: readSelections(context, KEY_DROP_JSON).also { dropCache = it }

    fun setDropSelections(context: Context, selections: Map<String, Set<String>>) {
        writeSelections(context, KEY_DROP_JSON, selections)
        dropCache = copySelections(selections)
        bumpSettingsVersion()
    }

    fun getRejectPickupSelections(context: Context): Map<String, Set<String>> =
        rejectPickupCache ?: readSelections(context, KEY_REJECT_PICKUP_JSON)
            .also { rejectPickupCache = it }

    fun setRejectPickupSelections(context: Context, selections: Map<String, Set<String>>) {
        writeSelections(context, KEY_REJECT_PICKUP_JSON, selections)
        rejectPickupCache = copySelections(selections)
        bumpSettingsVersion()
    }

    fun getRejectDropSelections(context: Context): Map<String, Set<String>> =
        rejectDropCache ?: readSelections(context, KEY_REJECT_DROP_JSON)
            .also { rejectDropCache = it }

    fun setRejectDropSelections(context: Context, selections: Map<String, Set<String>>) {
        writeSelections(context, KEY_REJECT_DROP_JSON, selections)
        rejectDropCache = copySelections(selections)
        bumpSettingsVersion()
    }

    fun getTotalRejectCount(context: Context): Int {
        var count = 0
        for ((_, set) in getRejectPickupSelections(context)) count += set.size
        for ((_, set) in getRejectDropSelections(context)) count += set.size
        return count
    }

    // ---------- User-added custom localities & folders ----------

    fun getCustomLocalities(context: Context): Map<String, List<String>> {
        customLocalitiesCache?.let { return it }
        val raw = prefs(context).getString(KEY_CUSTOM_JSON, null)
        if (raw == null) {
            customLocalitiesCache = emptyMap()
            return emptyMap()
        }
        val result = LinkedHashMap<String, List<String>>()
        try {
            val obj = JSONObject(raw)
            obj.keys().forEach { city ->
                val arr = obj.getJSONArray(city)
                val list = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) list.add(arr.getString(i))
                result[city] = list
            }
        } catch (_: Exception) {
        }
        customLocalitiesCache = result
        return result
    }

    fun addCustomLocality(context: Context, city: String, locality: String) {
        addCustomLocalities(context, city, listOf(locality))
    }

    fun addCustomLocalities(context: Context, city: String, localities: List<String>) {
        val cleanCity = city.trim()
        if (cleanCity.isEmpty()) return
        val clean = localities.map { it.trim() }.filter { it.isNotEmpty() }
        if (clean.isEmpty()) return

        val current = getCustomLocalities(context).toMutableMap()
        val existing = current[cleanCity].orEmpty().toMutableList()
        val seen = existing.map { it.lowercase() }.toMutableSet()
        for (loc in clean) {
            val k = loc.lowercase()
            if (k !in seen) {
                existing.add(loc)
                seen.add(k)
            }
        }
        current[cleanCity] = existing
        customLocalitiesCache = current.mapValues { it.value.toList() }
        bumpSettingsVersion()

        val obj = JSONObject()
        current.forEach { (c, list) -> obj.put(c, JSONArray(list)) }
        prefs(context).edit().putString(KEY_CUSTOM_JSON, obj.toString()).apply()
    }

    fun removeCustomCity(context: Context, city: String) {
        val cleanCity = city.trim()
        val current = getCustomLocalities(context).toMutableMap()
        if (current.remove(cleanCity) == null) return
        customLocalitiesCache = current.mapValues { it.value.toList() }
        bumpSettingsVersion()

        val obj = JSONObject()
        current.forEach { (c, list) -> obj.put(c, JSONArray(list)) }
        prefs(context).edit().putString(KEY_CUSTOM_JSON, obj.toString()).apply()

        val pickup = getPickupSelections(context).toMutableMap()
        if (pickup.remove(cleanCity) != null) setPickupSelections(context, pickup)
        val drop = getDropSelections(context).toMutableMap()
        if (drop.remove(cleanCity) != null) setDropSelections(context, drop)
        val rp = getRejectPickupSelections(context).toMutableMap()
        if (rp.remove(cleanCity) != null) setRejectPickupSelections(context, rp)
        val rd = getRejectDropSelections(context).toMutableMap()
        if (rd.remove(cleanCity) != null) setRejectDropSelections(context, rd)
    }

    // ---------- Keywords & Max KM ----------

    fun getPickupKeywords(context: Context): List<String> =
        pickupKeywordsCache ?: (prefs(context).getString(KEY_PICKUP_KEYWORDS, "") ?: "")
            .split("\n").map { it.trim() }.filter { it.isNotEmpty() }
            .also { pickupKeywordsCache = it }

    fun setPickupKeywords(context: Context, words: List<String>) {
        val clean = words.map { it.trim() }.filter { it.isNotEmpty() }
        pickupKeywordsCache = clean
        bumpSettingsVersion()
        prefs(context).edit().putString(KEY_PICKUP_KEYWORDS, clean.joinToString("\n")).apply()
    }

    fun getMaxPickupKm(context: Context): Float =
        maxPickupKmCache ?: prefs(context).getFloat(KEY_MAX_PICKUP_KM, 0f).coerceAtLeast(0f)
            .also { maxPickupKmCache = it }

    fun setMaxPickupKm(context: Context, km: Float) {
        val clean = km.coerceAtLeast(0f)
        maxPickupKmCache = clean
        bumpSettingsVersion()
        prefs(context).edit().putFloat(KEY_MAX_PICKUP_KM, clean).apply()
    }

    /** Original setting preserved: if Popup doesn't show Pickup KM, allow accepting on Drop match (default true). */
    fun isAllowPickupWhenKmMissing(context: Context): Boolean =
        allowMissingKmCache ?: prefs(context).getBoolean(KEY_ALLOW_MISSING_KM, true)
            .also { allowMissingKmCache = it }

    fun setAllowPickupWhenKmMissing(context: Context, allow: Boolean) {
        allowMissingKmCache = allow
        bumpSettingsVersion()
        prefs(context).edit().putBoolean(KEY_ALLOW_MISSING_KM, allow).apply()
    }

    // ---------- Cache prewarm & compilation ----------

    fun prewarm(context: Context) {
        val app = context.applicationContext
        isPaused(app)
        getRules(app)
    }

    private fun getRules(context: Context): CompiledRules {
        val curVer = settingsVersion
        val cached = compiledRulesCache
        if (cached != null && cached.version == curVer) return cached

        val app = context.applicationContext
        val p = getPickupSelections(app)
        val d = getDropSelections(app)
        val rp = getRejectPickupSelections(app)
        val rd = getRejectDropSelections(app)
        val kw = getPickupKeywords(app)
        val maxKm = getMaxPickupKm(app)
        val custom = getCustomLocalities(app)

        val pickupAccept = compileRuleMap(app, p, custom)
        val dropAccept = compileRuleMap(app, d, custom)
        val pickupReject = compileRuleMap(app, rp, custom)
        val dropReject = compileRuleMap(app, rd, custom)
        val compiledKeywords = kw.mapNotNull { raw ->
            val norm = normalize(raw)
            if (norm.isEmpty()) null else CompiledKeyword(
                label = raw,
                regex = wordRegex(norm),
                compact = NON_ALNUM_RE.replace(norm, "")
            )
        }
        val rules = CompiledRules(
            version = curVer,
            pickupAccept = pickupAccept,
            dropAccept = dropAccept,
            pickupReject = pickupReject,
            dropReject = dropReject,
            pickupKeywords = compiledKeywords,
            maxPickupKm = maxKm,
            hasPickupRestriction = pickupAccept.isNotEmpty() || compiledKeywords.isNotEmpty() || maxKm > 0f,
            hasDropAccept = dropAccept.isNotEmpty()
        )
        compiledRulesCache = rules
        return rules
    }

    private fun compileLocality(label: String): CompiledLocality? {
        val norm = normalize(label)
        if (norm.isEmpty()) return null
        val regs = ArrayList<Regex>(3)
        regs.add(wordRegex(norm))
        var secPair: Pair<Regex, List<Regex>>? = null
        val secSplit = SECTOR_SPLIT_RE.find(norm)
        if (secSplit != null) {
            val part1 = wordRegex(secSplit.groupValues[1])
            val part2 = secSplit.groupValues[2]
            val p2List = listOf(
                wordRegex(part2),
                wordRegex(part2.replaceFirst("sector ", "sec "))
            )
            secPair = part1 to p2List
        }
        val secM = SEC_ABBREV_RE.find(norm)
        if (secM != null) regs.add(wordRegex("sec ${secM.groupValues[1]}"))
        val phM = PHASE_ABBREV_RE.find(norm)
        if (phM != null) regs.add(wordRegex("${phM.groupValues[1]} ph ${phM.groupValues[2]}"))

        return CompiledLocality(
            label = label,
            norm = norm,
            isGeneric = GENERIC_LOCALITY_RE.matches(norm),
            regexes = regs,
            sectorPair = secPair
        )
    }

    private fun compileRuleMap(
        app: Context,
        selections: Map<String, Set<String>>,
        customFolders: Map<String, List<String>>
    ): List<CompiledCityRule> {
        if (selections.isEmpty()) return emptyList()
        val out = ArrayList<CompiledCityRule>(selections.size)
        for ((city, localities) in selections) {
            val cityNorm = normalize(city)
            if (cityNorm.isEmpty() || localities.isEmpty()) continue
            val isCustom = !isVerifiedCityKey(app, cityNorm)
            val isZone = !isCustom && cityNorm.startsWith(ZONE_PREFIX)
            val targetCity = if (isZone) "delhi" else cityNorm
            val matchAll = localities.contains(ALL_MARKER)

            if (isCustom) {
                val rawLocs = if (matchAll) customFolders[city].orEmpty() else localities.toList()
                val compiledLocs = rawLocs.mapNotNull { compileLocality(it) }
                if (compiledLocs.isEmpty()) continue
                out.add(
                    CompiledCityRule(
                        cityNorm = cityNorm,
                        isCustomFolder = true,
                        isZone = false,
                        targetCityNorm = targetCity,
                        matchAll = matchAll,
                        aliasRegexes = emptyList(),
                        pinRegex = null,
                        zonePins = emptySet(),
                        zoneAllRegexes = emptyList(),
                        localities = compiledLocs
                    )
                )
            } else {
                val aliasRegs = cityAliases(targetCity).map { wordRegex(it) }
                val pinReg = CITY_PIN_PREFIXES[targetCity]
                val zPins = if (isZone && matchAll) zonePins(app, cityNorm) else emptySet()
                val zLocRegs = if (isZone && matchAll) {
                    zoneNames(app, cityNorm).mapNotNull { normalize(it).takeIf { n -> n.isNotEmpty() }?.let(::wordRegex) }
                } else emptyList()
                val compiledLocs = if (matchAll) emptyList() else localities.filter { it != ALL_MARKER }.mapNotNull { compileLocality(it) }
                out.add(
                    CompiledCityRule(
                        cityNorm = cityNorm,
                        isCustomFolder = false,
                        isZone = isZone,
                        targetCityNorm = targetCity,
                        matchAll = matchAll,
                        aliasRegexes = aliasRegs,
                        pinRegex = pinReg,
                        zonePins = zPins,
                        zoneAllRegexes = zLocRegs,
                        localities = compiledLocs
                    )
                )
            }
        }
        return out
    }

    // ---------- Fast Order Evaluation (Hot Path) ----------

    fun matchesRejectText(context: Context, rawScreenText: String): Boolean =
        evaluateScreenText(context, rawScreenText).decision == Decision.REJECT

    fun matchesScreenText(context: Context, rawScreenText: String): Boolean =
        evaluateScreenText(context, rawScreenText).decision == Decision.ACCEPT

    fun evaluateScreenText(context: Context, rawScreenText: String): MatchResult {
        val rules = getRules(context)
        val split = splitOrderDetailed(rawScreenText)
        val fullNorm = normalize(rawScreenText)
        val pickupNorm = split.pickup
        val dropNorm = split.drop

        // 1. REJECT (R) ALWAYS BEATS ACCEPT (A)
        if (rules.pickupReject.isNotEmpty() && matchesCompiledRules(rules.pickupReject, pickupNorm, fullNorm)) {
            return MatchResult(Decision.REJECT, "REJECT (R) pickup match")
        }
        if (rules.dropReject.isNotEmpty() && matchesCompiledRules(rules.dropReject, dropNorm, fullNorm)) {
            return MatchResult(Decision.REJECT, "REJECT (R) drop match")
        }

        // 2. If Drop (A) is empty, accept NOTHING
        if (!rules.hasDropAccept) {
            return MatchResult(Decision.NON_MATCH, "Drop (A) khali hai")
        }

        // 3. Drop (A) must match
        if (!matchesCompiledRules(rules.dropAccept, dropNorm, fullNorm)) {
            return MatchResult(Decision.NON_MATCH, "Drop (A) match nahi hua")
        }

        // 4. Pickup check (original settings behavior preserved):
        //    - Neither set -> pickup free (accept from anywhere)
        //    - Only Location/Keywords set -> Location/Keywords must match
        //    - Only Max KM set -> KM must be <= Max KM
        //    - BOTH set -> BOTH Location/Keywords AND Max KM must match
        //    - If KM is missing on card, respect isAllowPickupWhenKmMissing (default true)
        if (!rules.hasPickupRestriction) {
            return MatchResult(Decision.ACCEPT, "Drop (A) match (pickup free)")
        }

        val hasPickupLoc = rules.pickupAccept.isNotEmpty() || rules.pickupKeywords.isNotEmpty()
        val locMatched = !hasPickupLoc ||
            (rules.pickupAccept.isNotEmpty() && matchesCompiledRules(rules.pickupAccept, pickupNorm, fullNorm)) ||
            (rules.pickupKeywords.isNotEmpty() && matchesKeywords(rules.pickupKeywords, pickupNorm))

        if (!locMatched) {
            return MatchResult(Decision.NON_MATCH, "Pickup (A) match nahi hua")
        }

        if (rules.maxPickupKm > 0f) {
            val distKm = if (split.confident) extractDistanceKm(pickupNorm) else null
            val allowMissing = isAllowPickupWhenKmMissing(context)
            if (distKm == null) {
                return if (allowMissing) {
                    MatchResult(Decision.ACCEPT, "Drop (A) match (pickup KM card me nahi tha)")
                } else {
                    MatchResult(Decision.NON_MATCH, "Pickup KM nahi mila (skip)")
                }
            }
            if (distKm > rules.maxPickupKm + 0.0001f) {
                return MatchResult(Decision.NON_MATCH, "Pickup ${distKm}km > max ${rules.maxPickupKm}km")
            }
            return MatchResult(Decision.ACCEPT, "Pickup ${distKm}km <= ${rules.maxPickupKm}km + Drop (A)")
        }

        return MatchResult(Decision.ACCEPT, "Pickup + Drop (A) match")
    }

    private fun matchesKeywords(keywords: List<CompiledKeyword>, pickupNorm: String): Boolean {
        var compact: String? = null
        for (i in keywords.indices) {
            val kw = keywords[i]
            if (kw.regex.containsMatchIn(pickupNorm)) return true
            if (kw.compact.length >= 5) {
                val c = compact ?: NON_ALNUM_RE.replace(pickupNorm, "").also { compact = it }
                if (c.contains(kw.compact)) return true
            }
        }
        return false
    }

    private fun matchesCompiledRules(
        rules: List<CompiledCityRule>,
        segmentNorm: String,
        fullNorm: String
    ): Boolean {
        for (i in rules.indices) {
            val rule = rules[i]
            if (rule.isCustomFolder) {
                for (j in rule.localities.indices) {
                    if (localityMatchesCompiled(segmentNorm, rule.localities[j])) return true
                }
                continue
            }

            val cityMatched = cityRuleMatches(rule, segmentNorm)
            if (rule.matchAll) {
                if (cityMatched) {
                    if (!rule.isZone) return true
                    if (zoneAnyMatchCompiled(rule, segmentNorm)) return true
                    continue
                }
                if (rule.isZone && !mentionsOtherKnownCity("delhi", segmentNorm) &&
                    zoneAnyMatchCompiled(rule, segmentNorm)
                ) {
                    return true
                }
                continue
            }

            if (!cityMatched && mentionsOtherKnownCity(rule.targetCityNorm, segmentNorm)) continue
            val fullCardCityMatched = cityMatched || cityRuleMatches(rule, fullNorm)
            for (j in rule.localities.indices) {
                val loc = rule.localities[j]
                if ((cityMatched || !loc.isGeneric || fullCardCityMatched) &&
                    localityMatchesCompiled(segmentNorm, loc)
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun localityMatchesCompiled(text: String, loc: CompiledLocality): Boolean {
        for (i in loc.regexes.indices) {
            if (loc.regexes[i].containsMatchIn(text)) return true
        }
        val pair = loc.sectorPair
        if (pair != null && pair.first.containsMatchIn(text)) {
            for (i in pair.second.indices) {
                if (pair.second[i].containsMatchIn(text)) return true
            }
        }
        return false
    }

    private fun cityRuleMatches(rule: CompiledCityRule, text: String): Boolean {
        val t = if (rule.targetCityNorm == "noida") GREATER_NOIDA_RE.replace(text, " ") else text
        for (i in rule.aliasRegexes.indices) {
            if (rule.aliasRegexes[i].containsMatchIn(t)) return true
        }
        return rule.pinRegex?.containsMatchIn(text) == true
    }

    private fun zoneAnyMatchCompiled(rule: CompiledCityRule, text: String): Boolean {
        for (i in rule.zoneAllRegexes.indices) {
            if (rule.zoneAllRegexes[i].containsMatchIn(text)) return true
        }
        if (rule.zonePins.isNotEmpty()) {
            for (m in PIN_RE.findAll(text)) {
                if (m.value in rule.zonePins) return true
            }
        }
        return false
    }

    private fun mentionsOtherKnownCity(targetCityNorm: String, text: String): Boolean {
        for (cityKey in CITY_ALIASES.keys) {
            if (cityKey == targetCityNorm) continue
            if (targetCityNorm == "greater noida" && cityKey == "noida") continue
            val t = if (cityKey == "noida") GREATER_NOIDA_RE.replace(text, " ") else text
            val aliases = CITY_ALIASES[cityKey] ?: continue
            for (i in aliases.indices) {
                if (wordRegex(aliases[i]).containsMatchIn(t)) return true
            }
            val pinRe = CITY_PIN_PREFIXES[cityKey]
            if (pinRe != null && pinRe.containsMatchIn(text)) return true
        }
        return false
    }

    // ---------- Distance parser ----------

    private fun hasDistanceUnitHint(text: String): Boolean {
        var hasDigit = false
        for (i in text.indices) {
            if (text[i] in '0'..'9') {
                hasDigit = true
                break
            }
        }
        if (!hasDigit) return false
        return text.contains("km", ignoreCase = true) ||
            text.contains("meter", ignoreCase = true) ||
            text.contains("mtr", ignoreCase = true) ||
            text.contains(" m)", ignoreCase = true) ||
            text.contains(" m ", ignoreCase = true)
    }

    fun extractDistanceKm(text: String): Float? {
        if (!hasDistanceUnitHint(text)) return null
        for (m in DIST_TOKEN_RE.findAll(text)) {
            val rawNum = m.groupValues.getOrNull(1)?.replace(',', '.') ?: continue
            val unit = m.groupValues.getOrNull(2)?.lowercase() ?: "km"
            val valNum = rawNum.toFloatOrNull() ?: continue
            if (unit == "m") {
                if (valNum < 50f) continue
                val after = text.substring(
                    (m.range.last + 1).coerceAtMost(text.length),
                    (m.range.last + 14).coerceAtMost(text.length)
                )
                val prevCh = if (m.range.first > 0) text[m.range.first - 1] else ' '
                if (prevCh != '(' && !METER_QUAL_RE.containsMatchIn(after)) continue
            }
            val km = if (unit.startsWith("m")) valNum / 1000f else valNum
            val ctxStart = (m.range.first - 24).coerceAtLeast(0)
            val ctxEnd = (m.range.last + 25).coerceAtMost(text.length)
            val around = text.substring(ctxStart, ctxEnd)
            if (!NON_PICKUP_DIST_TAG_RE.containsMatchIn(around)) {
                return km
            }
        }
        return null
    }

    // ---------- Pickup / Drop splitter ----------

    private fun isNonPlaceHeaderLine(line: String): Boolean {
        val t = line.trim().lowercase()
        if (t.isEmpty()) return true
        if (t == "skip" || t.startsWith("skip ")) return true
        if (FARE_ONLY_RE.containsMatchIn(t)) return true
        if (TOTAL_TRIP_TAG_RE.containsMatchIn(t)) return true
        if (KM_HEADER_RE.containsMatchIn(t)) return true
        return false
    }

    private fun splitOrderDetailed(rawText: String): OrderSplit {
        var t = rawText
        val acc = ACCEPT_IN_RE.find(t)
        if (acc != null) t = t.substring(0, acc.range.first)

        val lines = t.split(LINE_SPLIT_RE).map { it.trim() }.filter { it.isNotEmpty() }

        val pLabelIdx = lines.indexOfFirst {
            PICKUP_LABEL_RE.containsMatchIn(it) && !DROP_LABEL_RE.containsMatchIn(it)
        }
        val dSearchStart = if (pLabelIdx >= 0) pLabelIdx + 1 else 1
        val dLabelIdx = if (dSearchStart < lines.size) {
            (dSearchStart until lines.size).firstOrNull {
                DROP_LABEL_RE.containsMatchIn(lines[it]) && !PICKUP_LABEL_RE.containsMatchIn(lines[it])
            } ?: -1
        } else -1

        if (pLabelIdx >= 0 && dLabelIdx > pLabelIdx) {
            return OrderSplit(
                normalize(lines.subList(pLabelIdx, dLabelIdx).joinToString(" | ")),
                normalize(lines.subList(dLabelIdx, lines.size).joinToString(" | ")),
                confident = true
            )
        }

        val legDistIdx = lines.indices.filter { idx ->
            val line = lines[idx]
            !TOTAL_TRIP_TAG_RE.containsMatchIn(line) &&
                !NON_PICKUP_DIST_TAG_RE.containsMatchIn(line) &&
                KM_HEADER_RE.containsMatchIn(line) &&
                (line.length <= 45 || line.trim().startsWith("(") || STANDALONE_KM_RE.matches(line.trim()))
        }

        if (legDistIdx.size >= 2) {
            val firstIdx = legDistIdx[0]
            val secondIdx = legDistIdx[1]
            val firstTrimmed = lines[firstIdx].trim()
            val secondTrimmed = lines[secondIdx].trim()

            var s1 = firstIdx
            var pulledFirst = false
            if (firstIdx > 0 && (firstTrimmed.startsWith("(") || STANDALONE_KM_RE.matches(firstTrimmed)) &&
                !isNonPlaceHeaderLine(lines[firstIdx - 1])
            ) {
                s1 = firstIdx - 1
                pulledFirst = true
            }

            var s2 = secondIdx
            if (secondIdx - 1 > firstIdx &&
                (secondTrimmed.startsWith("(") || (pulledFirst && STANDALONE_KM_RE.matches(secondTrimmed))) &&
                !isNonPlaceHeaderLine(lines[secondIdx - 1])
            ) {
                s2 = secondIdx - 1
            }

            if (s2 > s1) {
                return OrderSplit(
                    normalize(lines.subList(s1, s2).joinToString(" | ")),
                    normalize(lines.subList(s2, lines.size).joinToString(" | ")),
                    confident = true
                )
            }
        }

        if (pLabelIdx < 0 && dLabelIdx > 0) {
            val startPick = if (FARE_ONLY_RE.containsMatchIn(lines[0]) && dLabelIdx > 1) 1 else 0
            return OrderSplit(
                normalize(lines.subList(startPick, dLabelIdx).joinToString(" | ")),
                normalize(lines.subList(dLabelIdx, lines.size).joinToString(" | ")),
                confident = true
            )
        }

        if (legDistIdx.size == 1 && dLabelIdx < 0) {
            val onlyIdx = legDistIdx[0]
            val startPick = if (lines.isNotEmpty() && FARE_ONLY_RE.containsMatchIn(lines[0])) 1 else 0
            val onlyTrimmed = lines[onlyIdx].trim()
            var dropStart = onlyIdx
            if (onlyIdx - 1 > startPick &&
                (onlyTrimmed.startsWith("(") || STANDALONE_KM_RE.matches(onlyTrimmed)) &&
                !isNonPlaceHeaderLine(lines[onlyIdx - 1])
            ) {
                dropStart = onlyIdx - 1
            }
            if (dropStart > startPick) {
                return OrderSplit(
                    normalize(lines.subList(startPick, dropStart).joinToString(" | ")),
                    normalize(lines.subList(dropStart, lines.size).joinToString(" | ")),
                    confident = true
                )
            }
        }

        val addrEndIdx = lines.indices.filter {
            lines[it].length >= 16 && PIN_LINE_RE.containsMatchIn(lines[it])
        }
        if (addrEndIdx.size >= 2) {
            val splitAfterFirstAddr = addrEndIdx[0] + 1
            if (splitAfterFirstAddr < lines.size) {
                val startPick = if (FARE_ONLY_RE.containsMatchIn(lines[0]) && splitAfterFirstAddr > 1) 1 else 0
                return OrderSplit(
                    normalize(lines.subList(startPick, splitAfterFirstAddr).joinToString(" | ")),
                    normalize(lines.subList(splitAfterFirstAddr, lines.size).joinToString(" | ")),
                    confident = true
                )
            }
        }

        val all = normalize(t)
        return OrderSplit(all, all, confident = false)
    }

    // ---------- Helpers ----------

    private fun wordRegex(phrase: String): Regex = WORD_CACHE.getOrPut(phrase) {
        val body = phrase.trim().split(WORD_SPLIT_RE)
            .filter { it.isNotEmpty() }
            .joinToString("[\\s\\-]*") { Regex.escape(it) }
        Regex("(?<![a-z0-9])" + body + "(?![a-z0-9])")
    }

    private fun verifiedCityKeysNorm(context: Context): Set<String> {
        verifiedCityKeysNormCache?.let { return it }
        val keys = LocationRepository.loadVerifiedCities(context.applicationContext)
            .keys.mapTo(HashSet()) { normalize(it) }
        if (keys.isNotEmpty()) verifiedCityKeysNormCache = keys
        return keys
    }

    private fun isVerifiedCityKey(context: Context, cityNorm: String): Boolean {
        if (cityNorm.startsWith(ZONE_PREFIX)) return true
        if (CITY_ALIASES.containsKey(cityNorm)) return true
        return cityNorm in verifiedCityKeysNorm(context)
    }

    private fun zoneNames(context: Context, zoneNorm: String): List<String> {
        var m = zoneNamesCache
        if (m == null) {
            m = LocationRepository.loadVerifiedCities(context.applicationContext)
                .entries.filter { normalize(it.key).startsWith(ZONE_PREFIX) }
                .associate { normalize(it.key) to it.value }
            zoneNamesCache = m
        }
        return m[zoneNorm].orEmpty()
    }

    private fun zonePins(context: Context, zoneNorm: String): Set<String> {
        var m = zonePinsCache
        if (m == null) {
            m = LocationRepository.loadZonePins(context.applicationContext)
                .entries.associate { normalize(it.key) to it.value }
            zonePinsCache = m
        }
        return m[zoneNorm].orEmpty()
    }

    private fun cityAliases(normalizedCity: String): List<String> =
        CITY_ALIASES[normalizedCity] ?: listOf(normalizedCity)

    private fun normalize(s: String): String {
        val len = s.length
        if (len == 0) return ""
        val sb = StringBuilder(len)
        var inSpace = true
        for (i in 0 until len) {
            val ch = s[i]
            if (ch.isWhitespace()) {
                if (!inSpace) {
                    sb.append(' ')
                    inSpace = true
                }
            } else {
                sb.append(ch.lowercaseChar())
                inSpace = false
            }
        }
        if (sb.isNotEmpty() && sb[sb.length - 1] == ' ') sb.setLength(sb.length - 1)
        return sb.toString()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun readSelections(context: Context, key: String): Map<String, Set<String>> {
        val raw = prefs(context).getString(key, null) ?: return emptyMap()
        val result = LinkedHashMap<String, Set<String>>()
        try {
            val obj = JSONObject(raw)
            obj.keys().forEach { city ->
                val arr = obj.getJSONArray(city)
                val set = mutableSetOf<String>()
                for (i in 0 until arr.length()) set.add(arr.getString(i))
                result[city] = set
            }
        } catch (_: Exception) {
        }
        return result
    }

    private fun writeSelections(context: Context, key: String, selections: Map<String, Set<String>>) {
        val obj = JSONObject()
        selections.forEach { (city, set) -> obj.put(city, JSONArray(set.toList())) }
        prefs(context).edit().putString(key, obj.toString()).apply()
    }
}

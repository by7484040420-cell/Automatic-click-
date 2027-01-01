package com.bipin.clicker

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.bipin.clicker.databinding.ActivityAreaPreferenceBinding

private enum class Tab { PICKUP, DROP }

class AreaPreferenceActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAreaPreferenceBinding

    private var currentTab = Tab.PICKUP
    private var allCities: Map<String, List<String>> = emptyMap()
    private var verifiedCityNames: Set<String> = emptySet()

    // Working (unsaved) selections: A = Accept, R = Reject (Reject always beats Accept)
    private val workingPickupA = mutableMapOf<String, MutableSet<String>>()
    private val workingDropA = mutableMapOf<String, MutableSet<String>>()
    private val workingPickupR = mutableMapOf<String, MutableSet<String>>()
    private val workingDropR = mutableMapOf<String, MutableSet<String>>()

    private val expandedCities = mutableSetOf<String>()
    private val searchHandler = Handler(Looper.getMainLooper())
    private var pendingSearchRunnable: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (UpdateManager.enforceKillSwitchIfNeeded(this, this) || UpdateManager.showBlockedNow(this)) {
            finish()
            return
        }
        if (!PermissionManager.isEverythingReady(this)) {
            Toast.makeText(
                this,
                "Pehle sabhi settings ON karein, tabhi Location set hogi",
                Toast.LENGTH_LONG
            ).show()
            startActivity(android.content.Intent(this, PermissionSetupActivity::class.java))
            finish()
            return
        }
        binding = ActivityAreaPreferenceBinding.inflate(layoutInflater)
        setContentView(binding.root)

        verifiedCityNames = LocationRepository.loadVerifiedCities(this).keys
        allCities = LocationRepository.loadAllCitiesWithCustom(this)

        loadWorkingStateFrom(AreaPrefs.getPickupSelections(this), workingPickupA)
        loadWorkingStateFrom(AreaPrefs.getDropSelections(this), workingDropA)
        loadWorkingStateFrom(AreaPrefs.getRejectPickupSelections(this), workingPickupR)
        loadWorkingStateFrom(AreaPrefs.getRejectDropSelections(this), workingDropR)

        binding.pickupKeywords.setText(AreaPrefs.getPickupKeywords(this).joinToString(", "))
        val savedMaxKm = AreaPrefs.getMaxPickupKm(this)
        binding.etMaxPickupKm.setText(
            if (savedMaxKm > 0f) {
                if (savedMaxKm % 1f == 0f) savedMaxKm.toInt().toString() else savedMaxKm.toString()
            } else {
                ""
            }
        )

        binding.btnDistOff.setOnClickListener { binding.etMaxPickupKm.setText("") }
        binding.btnDist05.setOnClickListener { binding.etMaxPickupKm.setText("0.5") }
        binding.btnDist06.setOnClickListener { binding.etMaxPickupKm.setText("0.6") }
        binding.btnDist1.setOnClickListener { binding.etMaxPickupKm.setText("1") }
        binding.btnDist2.setOnClickListener { binding.etMaxPickupKm.setText("2") }
        binding.btnDist3.setOnClickListener { binding.etMaxPickupKm.setText("3") }
        binding.btnDist5.setOnClickListener { binding.etMaxPickupKm.setText("5") }
        binding.etMaxPickupKm.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                refreshDistanceButtons()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        refreshDistanceButtons()

        binding.btnTabPickup.setOnClickListener { switchTab(Tab.PICKUP) }
        binding.btnTabDrop.setOnClickListener { switchTab(Tab.DROP) }
        binding.btnSaveAreas.setOnClickListener { saveAndFinish() }

        binding.btnResetAll.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Sab location hatao?")
                .setMessage("Pickup/Drop Accept (A), Reject (R), distance aur khaas naam sab hat jayenge.")
                .setPositiveButton("Haan, sab hatao") { _, _ ->
                    workingPickupA.clear()
                    workingDropA.clear()
                    workingPickupR.clear()
                    workingDropR.clear()
                    binding.pickupKeywords.setText("")
                    binding.etMaxPickupKm.setText("")
                    AreaPrefs.setPickupSelections(this, emptyMap())
                    AreaPrefs.setDropSelections(this, emptyMap())
                    AreaPrefs.setRejectPickupSelections(this, emptyMap())
                    AreaPrefs.setRejectDropSelections(this, emptyMap())
                    AreaPrefs.setPickupKeywords(this, emptyList())
                    AreaPrefs.setMaxPickupKm(this, 0f)
                    AreaPrefs.setAllowPickupWhenKmMissing(this, false)
                    renderCities()
                    Toast.makeText(this, "Sab location hat gaye", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Nahi", null)
                .show()
        }

        binding.locationSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                pendingSearchRunnable?.let { searchHandler.removeCallbacks(it) }
                val r = Runnable {
                    if (!isFinishing && !isDestroyed) renderCities()
                }
                pendingSearchRunnable = r
                searchHandler.postDelayed(r, 40L)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        switchTab(Tab.PICKUP)
    }

    override fun onDestroy() {
        pendingSearchRunnable?.let { searchHandler.removeCallbacks(it) }
        super.onDestroy()
    }

    private fun loadWorkingStateFrom(
        saved: Map<String, Set<String>>,
        target: MutableMap<String, MutableSet<String>>
    ) {
        target.clear()
        saved.forEach { (city, set) -> target[city] = set.toMutableSet() }
    }

    private fun switchTab(tab: Tab) {
        currentTab = tab
        binding.btnTabPickup.alpha = if (tab == Tab.PICKUP) 1f else 0.5f
        binding.btnTabDrop.alpha = if (tab == Tab.DROP) 1f else 0.5f
        binding.pickupFilterBox.visibility = if (tab == Tab.PICKUP) View.VISIBLE else View.GONE
        renderCities()
    }

    private fun activeAcceptMap(): MutableMap<String, MutableSet<String>> =
        if (currentTab == Tab.PICKUP) workingPickupA else workingDropA

    private fun activeRejectMap(): MutableMap<String, MutableSet<String>> =
        if (currentTab == Tab.PICKUP) workingPickupR else workingDropR

    private fun refreshDistanceButtons() {
        val currentKm = binding.etMaxPickupKm.text?.toString()?.trim()?.replace(',', '.')?.toFloatOrNull() ?: 0f
        val offColor = ColorStateList.valueOf(Color.parseColor("#1B232C"))
        val activeAmber = ColorStateList.valueOf(Color.parseColor("#F59E0B"))
        val activeRed = ColorStateList.valueOf(Color.parseColor("#EF4444"))
        binding.btnDistOff.backgroundTintList = if (currentKm <= 0f) activeRed else offColor
        val presets = listOf(
            binding.btnDist05 to 0.5f,
            binding.btnDist06 to 0.6f,
            binding.btnDist1 to 1f,
            binding.btnDist2 to 2f,
            binding.btnDist3 to 3f,
            binding.btnDist5 to 5f,
        )
        for ((btn, kmVal) in presets) {
            val isMatch = currentKm > 0f && kotlin.math.abs(currentKm - kmVal) < 0.001f
            btn.backgroundTintList = if (isMatch) activeAmber else offColor
        }
    }

    private fun styleBox(tv: TextView, isActive: Boolean, isReject: Boolean) {
        val dp = resources.displayMetrics.density
        val activeHex = if (isReject) "#EF4444" else "#10B981"
        val idleText = if (isReject) "#EF4444" else "#10B981"
        tv.setTextColor(if (isActive) Color.parseColor("#FFFFFF") else Color.parseColor(idleText))
        tv.background = GradientDrawable().apply {
            cornerRadius = 8 * dp
            setColor(if (isActive) Color.parseColor(activeHex) else Color.parseColor("#1B232C"))
            setStroke(
                (1 * dp).toInt().coerceAtLeast(1),
                if (isActive) Color.parseColor(activeHex) else Color.parseColor("#25303C")
            )
        }
    }

    private fun makeBox(label: String, isActive: Boolean, isReject: Boolean): TextView {
        val dp = resources.displayMetrics.density
        val sizePx = (40 * dp).toInt()
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                marginStart = (6 * dp).toInt()
            }
            styleBox(this, isActive, isReject)
        }
    }

    private fun showNewFolderDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 8)
        }
        val etName = EditText(this).apply {
            hint = "Folder ka naam (jaise Mere Hot Areas)"
        }
        val etList = EditText(this).apply {
            hint = "Comma ya new line se jagah likhein\n(jaise: Sector 18, Sector 62, Noida City Center)"
            minLines = 3
        }
        layout.addView(etName)
        layout.addView(etList)
        AlertDialog.Builder(this)
            .setTitle("Naya Custom Folder Banayein")
            .setView(layout)
            .setPositiveButton("Folder Save") { _, _ ->
                val name = etName.text.toString().trim()
                val locs = etList.text.toString()
                    .split(Regex("[,;\\n]+"))
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                if (name.isEmpty() || locs.isEmpty()) {
                    Toast.makeText(this, "Folder naam aur kam se kam 1 jagah likhein", Toast.LENGTH_SHORT).show()
                } else {
                    AreaPrefs.addCustomLocalities(this, name, locs)
                    allCities = LocationRepository.loadAllCitiesWithCustom(this)
                    expandedCities.add(name)
                    renderCities()
                    Toast.makeText(this, "Folder \"$name\" (${locs.size} jagah) ban gaya", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderCities() {
        binding.cityContainer.removeAllViews()
        val acceptMap = activeAcceptMap()
        val rejectMap = activeRejectMap()
        val query = binding.locationSearch.text?.toString()?.trim()?.lowercase().orEmpty()
        val rawQuery = binding.locationSearch.text?.toString()?.trim().orEmpty()

        val hintRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 4, 0, 10)
        }
        hintRow.addView(TextView(this).apply {
            text = "[A] = Accept (green) · [R] = Reject (red, hamesha jeetega)"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        hintRow.addView(Button(this).apply {
            text = "+ Folder"
            textSize = 11f
            setBackgroundColor(Color.parseColor("#1B232C"))
            setTextColor(Color.parseColor("#F59E0B"))
            setOnClickListener { showNewFolderDialog() }
        })
        binding.cityContainer.addView(hintRow)

        if (rawQuery.isNotEmpty()) {
            val exact = allCities.values.any { list -> list.any { it.equals(rawQuery, ignoreCase = true) } }
            if (!exact) {
                val niceName = rawQuery.split(" ").filter { it.isNotEmpty() }
                    .joinToString(" ") { w -> w.replaceFirstChar { c -> c.uppercase() } }
                binding.cityContainer.addView(TextView(this).apply {
                    text = "\"$niceName\" list me nahi mila — kis city me jodna hai:"
                    setTextColor(0xFFFFB74D.toInt())
                    textSize = 13f
                    setPadding(0, 8, 0, 6)
                })
                val scroll = android.widget.HorizontalScrollView(this)
                val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (cityName in allCities.keys) {
                    btnRow.addView(Button(this).apply {
                        text = "$cityName +A"
                        setOnClickListener {
                            AreaPrefs.addCustomLocality(this@AreaPreferenceActivity, cityName, niceName)
                            allCities = LocationRepository.loadAllCitiesWithCustom(this@AreaPreferenceActivity)
                            activeAcceptMap().getOrPut(cityName) { mutableSetOf() }.add(niceName)
                            expandedCities.add(cityName)
                            binding.locationSearch.setText("")
                            Toast.makeText(
                                this@AreaPreferenceActivity,
                                "$niceName ($cityName) [A] me jud gaya",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    })
                    btnRow.addView(Button(this).apply {
                        text = "+R"
                        setOnClickListener {
                            AreaPrefs.addCustomLocality(this@AreaPreferenceActivity, cityName, niceName)
                            allCities = LocationRepository.loadAllCitiesWithCustom(this@AreaPreferenceActivity)
                            activeRejectMap().getOrPut(cityName) { mutableSetOf() }.add(niceName)
                            expandedCities.add(cityName)
                            binding.locationSearch.setText("")
                            Toast.makeText(
                                this@AreaPreferenceActivity,
                                "$niceName ($cityName) [R] Reject me jud gaya",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    })
                }
                scroll.addView(btnRow)
                binding.cityContainer.addView(scroll)
            }
        }

        for ((city, allLocalities) in allCities) {
            val localities = if (query.isEmpty()) allLocalities else allLocalities.filter {
                city.lowercase().contains(query) || it.lowercase().contains(query)
            }
            if (query.isNotEmpty() && localities.isEmpty() && !city.lowercase().contains(query)) continue

            val isExpanded = if (query.isNotEmpty()) localities.size <= 80 else city in expandedCities
            val isAllAccept = acceptMap[city]?.contains(AreaPrefs.ALL_MARKER) == true
            val isAllReject = rejectMap[city]?.contains(AreaPrefs.ALL_MARKER) == true

            val section = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 8, 0, 8)
            }

            val headerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val expandArrow = TextView(this).apply {
                text = (if (isExpanded) "\u25BE " else "\u25B8 ") + "$city (${localities.size})"
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                setPadding(0, 10, 8, 10)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val btnCityA = makeBox("A", isActive = isAllAccept, isReject = false)
            val btnCityR = makeBox("R", isActive = isAllReject, isReject = true)

            headerRow.addView(expandArrow)
            headerRow.addView(btnCityA)
            headerRow.addView(btnCityR)

            if (city !in verifiedCityNames) {
                headerRow.addView(TextView(this).apply {
                    text = "  \u2716"
                    textSize = 16f
                    setTextColor(0xFFEF5350.toInt())
                    setPadding(12, 8, 4, 8)
                    setOnClickListener {
                        AlertDialog.Builder(this@AreaPreferenceActivity)
                            .setTitle("\"$city\" folder hatayein?")
                            .setMessage("Is poore folder ki sab jagah hat jayengi.")
                            .setPositiveButton("Haan, hatao") { _, _ ->
                                AreaPrefs.removeCustomCity(this@AreaPreferenceActivity, city)
                                workingPickupA.remove(city)
                                workingDropA.remove(city)
                                workingPickupR.remove(city)
                                workingDropR.remove(city)
                                expandedCities.remove(city)
                                allCities = LocationRepository.loadAllCitiesWithCustom(this@AreaPreferenceActivity)
                                renderCities()
                            }
                            .setNegativeButton("Nahi", null)
                            .show()
                    }
                })
            }

            val childContainer = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = if (isExpanded) View.VISIBLE else View.GONE
                setPadding(16, 4, 0, 4)
            }

            var childrenBuilt = false
            var displayLimit = 150 // Lazy-load first 150 localities

            fun refreshHeaderBoxes() {
                styleBox(btnCityA, isActive = acceptMap[city]?.contains(AreaPrefs.ALL_MARKER) == true, isReject = false)
                styleBox(btnCityR, isActive = rejectMap[city]?.contains(AreaPrefs.ALL_MARKER) == true, isReject = true)
            }

            fun buildChildRows() {
                childContainer.removeAllViews()
                childrenBuilt = true
                val curA = acceptMap[city] ?: mutableSetOf()
                val curR = rejectMap[city] ?: mutableSetOf()
                val curAllA = curA.contains(AreaPrefs.ALL_MARKER)
                val curAllR = curR.contains(AreaPrefs.ALL_MARKER)

                val addRow = LinearLayout(this@AreaPreferenceActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 6, 0, 10)
                }
                val input = EditText(this@AreaPreferenceActivity).apply {
                    hint = "Naya sector/area likhein"
                    setTextColor(Color.WHITE)
                    setHintTextColor(Color.parseColor("#8A99A8"))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val addABtn = makeBox("+A", isActive = true, isReject = false)
                val addRBtn = makeBox("+R", isActive = true, isReject = true)
                addABtn.setOnClickListener {
                    val value = input.text.toString().trim()
                    if (value.isNotEmpty()) {
                        AreaPrefs.addCustomLocality(this@AreaPreferenceActivity, city, value)
                        allCities = LocationRepository.loadAllCitiesWithCustom(this@AreaPreferenceActivity)
                        acceptMap.getOrPut(city) { mutableSetOf() }.add(value)
                        expandedCities.add(city)
                        renderCities()
                    }
                }
                addRBtn.setOnClickListener {
                    val value = input.text.toString().trim()
                    if (value.isNotEmpty()) {
                        AreaPrefs.addCustomLocality(this@AreaPreferenceActivity, city, value)
                        allCities = LocationRepository.loadAllCitiesWithCustom(this@AreaPreferenceActivity)
                        rejectMap.getOrPut(city) { mutableSetOf() }.add(value)
                        expandedCities.add(city)
                        renderCities()
                    }
                }
                addRow.addView(input)
                addRow.addView(addABtn)
                addRow.addView(addRBtn)
                childContainer.addView(addRow)

                val slice = if (localities.size > displayLimit) localities.subList(0, displayLimit) else localities
                for (locality in slice) {
                    val locA = curAllA || curA.contains(locality)
                    val locR = curAllR || curR.contains(locality)

                    val row = LinearLayout(this@AreaPreferenceActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(8, 6, 4, 6)
                        when {
                            locR -> setBackgroundColor(Color.argb(45, 239, 68, 68))
                            locA -> setBackgroundColor(Color.argb(40, 16, 185, 129))
                        }
                    }

                    val tvLoc = TextView(this@AreaPreferenceActivity).apply {
                        text = locality
                        textSize = 14f
                        setTextColor(Color.WHITE)
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }

                    val boxA = makeBox("A", isActive = locA, isReject = false)
                    val boxR = makeBox("R", isActive = locR, isReject = true)

                    fun updateRowVisuals(aNow: Boolean, rNow: Boolean) {
                        styleBox(boxA, isActive = aNow, isReject = false)
                        styleBox(boxR, isActive = rNow, isReject = true)
                        row.setBackgroundColor(
                            when {
                                rNow -> Color.argb(45, 239, 68, 68)
                                aNow -> Color.argb(40, 16, 185, 129)
                                else -> Color.TRANSPARENT
                            }
                        )
                    }

                    boxA.setOnClickListener {
                        val setA = acceptMap.getOrPut(city) { mutableSetOf() }
                        val wasAllA = setA.contains(AreaPrefs.ALL_MARKER)
                        if (setA.contains(locality)) setA.remove(locality)
                        else if (!wasAllA) setA.add(locality)
                        if (setA.isEmpty()) acceptMap.remove(city)
                        refreshHeaderBoxes()
                        val nowA = acceptMap[city]?.let { it.contains(AreaPrefs.ALL_MARKER) || it.contains(locality) } == true
                        val nowR = rejectMap[city]?.let { it.contains(AreaPrefs.ALL_MARKER) || it.contains(locality) } == true
                        updateRowVisuals(nowA, nowR)
                    }

                    boxR.setOnClickListener {
                        val setR = rejectMap.getOrPut(city) { mutableSetOf() }
                        val wasAllR = setR.contains(AreaPrefs.ALL_MARKER)
                        if (setR.contains(locality)) setR.remove(locality)
                        else if (!wasAllR) setR.add(locality)
                        if (setR.isEmpty()) rejectMap.remove(city)
                        refreshHeaderBoxes()
                        val nowA = acceptMap[city]?.let { it.contains(AreaPrefs.ALL_MARKER) || it.contains(locality) } == true
                        val nowR = rejectMap[city]?.let { it.contains(AreaPrefs.ALL_MARKER) || it.contains(locality) } == true
                        updateRowVisuals(nowA, nowR)
                    }

                    row.addView(tvLoc)
                    row.addView(boxA)
                    row.addView(boxR)
                    childContainer.addView(row)
                }

                if (localities.size > displayLimit) {
                    val remaining = localities.size - displayLimit
                    childContainer.addView(Button(this@AreaPreferenceActivity).apply {
                        text = "Aur dikhayein (+150 / $remaining baaki)"
                        setOnClickListener {
                            displayLimit += 150
                            buildChildRows()
                        }
                    })
                }
            }

            if (isExpanded) buildChildRows()

            expandArrow.setOnClickListener {
                val nowVisible = childContainer.visibility != View.VISIBLE
                if (nowVisible) {
                    expandedCities.add(city)
                    if (!childrenBuilt) buildChildRows()
                    childContainer.visibility = View.VISIBLE
                } else {
                    expandedCities.remove(city)
                    childContainer.visibility = View.GONE
                }
                expandArrow.text = (if (nowVisible) "\u25BE " else "\u25B8 ") + "$city (${localities.size})"
            }

            btnCityA.setOnClickListener {
                val curAllA = acceptMap[city]?.contains(AreaPrefs.ALL_MARKER) == true
                if (curAllA) acceptMap.remove(city)
                else acceptMap[city] = mutableSetOf(AreaPrefs.ALL_MARKER)
                refreshHeaderBoxes()
                if (childContainer.visibility == View.VISIBLE) buildChildRows()
                else childrenBuilt = false
            }

            btnCityR.setOnClickListener {
                val curAllR = rejectMap[city]?.contains(AreaPrefs.ALL_MARKER) == true
                if (curAllR) rejectMap.remove(city)
                else rejectMap[city] = mutableSetOf(AreaPrefs.ALL_MARKER)
                refreshHeaderBoxes()
                if (childContainer.visibility == View.VISIBLE) buildChildRows()
                else childrenBuilt = false
            }

            section.addView(headerRow)
            section.addView(childContainer)
            binding.cityContainer.addView(section)
        }
    }

    private fun saveAndFinish() {
        val words = binding.pickupKeywords.text.toString()
            .split(Regex("[,;\\n]+")).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        AreaPrefs.setPickupSelections(this, workingPickupA)
        AreaPrefs.setDropSelections(this, workingDropA)
        AreaPrefs.setRejectPickupSelections(this, workingPickupR)
        AreaPrefs.setRejectDropSelections(this, workingDropR)
        AreaPrefs.setPickupKeywords(this, words)
        val maxKm = binding.etMaxPickupKm.text.toString().trim().replace(',', '.').toFloatOrNull()?.coerceAtLeast(0f) ?: 0f
        AreaPrefs.setMaxPickupKm(this, maxKm)
        AreaPrefs.setAllowPickupWhenKmMissing(this, true)

        val rejCount = AreaPrefs.getTotalRejectCount(this)
        val msg = when {
            workingDropA.isEmpty() ->
                "Saved! Dhyan dein: DROP (A) khali hai — kuch bhi accept nahi hoga"
            else ->
                "Saved! Accept rules + Reject (R): $rejCount"
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        finish()
    }
}

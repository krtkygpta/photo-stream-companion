package dev.cmf.photostream

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Picks a bonded watch and a photo, fits the photo for the round panel and streams it to the
 * Photo Stream app on the watch over the existing Nothing X bond: second connectGatt client,
 * channel key K, no new pairing and no popup. The watch app must be open (checked through PING
 * before the first chunk goes out).
 */
class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs by lazy { getSharedPreferences("photostream", MODE_PRIVATE) }

    private lateinit var status: TextView
    private lateinit var watchSummary: TextView
    private lateinit var photoInfo: TextView
    private lateinit var preview: ImageView
    private var devices: List<BluetoothDevice> = emptyList()
    private var selectedAddress: String? = null
    private var photo: Bitmap? = null
    private var sending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        askPermissions()
        refreshWatches()
    }

    override fun onResume() {
        super.onResume()
        refreshWatches()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshWatches()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_PHOTO || resultCode != RESULT_OK) return
        val uri = data?.data ?: run { status.text = "No photo chosen"; return }
        try {
            val bitmap = PhotoStream.decode(contentResolver, uri) ?: error("Could not read the photo")
            photo = bitmap
            preview.setImageBitmap(bitmap)
            preview.visibility = View.VISIBLE
            photoInfo.text = bitmap.width.toString() + " x " + bitmap.height + " px · " +
                PhotoStream.messageCount(bitmap.width, bitmap.height) + " messages"
            status.text = "Photo ready — open Photo Stream on the watch, then send"
        } catch (e: Exception) {
            photo = null
            preview.visibility = View.GONE
            photoInfo.text = "No photo chosen"
            status.text = "Cannot use this file: " + (e.message ?: e.javaClass.simpleName)
        }
    }

    // ---------- view helpers (same programmatic style as the installer) ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Float = 15f, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = size
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun button(text: String, action: () -> Unit) = MaterialButton(this).apply {
        this.text = text
        setOnClickListener {
            runCatching(action).onFailure {
                status.text = "Error: " + (it.message ?: it.javaClass.simpleName)
            }
        }
    }

    private fun card(titleText: String): LinearLayout {
        val card = MaterialCardView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(16))
        }
        card.addView(box)
        box.addView(label(titleText, 16f, bold = true))
        return box
    }

    private fun ViewGroup.addCard(box: LinearLayout) {
        addView(box.parent as ViewGroup)
    }

    private fun space(root: ViewGroup, height: Int) {
        root.addView(View(this), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(height)))
    }

    private fun buildUi() {
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(24))
        }
        scroll.addView(root)
        setContentView(scroll)

        root.addView(label("CMF Photo Stream", 24f, bold = true))
        status = label("Pair the watch in Nothing X, then choose a watch and a photo")
        root.addView(status)
        space(root, 8)

        val watchBox = card("1 · Your watch")
        watchSummary = label("No watch selected")
        watchBox.addView(watchSummary)
        space(watchBox, 8)
        watchBox.addView(button("Choose watch") { chooseWatch() })
        root.addCard(watchBox)
        space(root, 12)

        val photoBox = card("2 · Photo")
        photoInfo = label("No photo chosen")
        photoBox.addView(photoInfo)
        space(photoBox, 8)
        preview = ImageView(this).apply {
            visibility = View.GONE
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0xFF000000.toInt())
            layoutParams = LinearLayout.LayoutParams(dp(180), dp(180)).apply { gravity = Gravity.CENTER }
        }
        photoBox.addView(preview)
        space(photoBox, 8)
        photoBox.addView(button("Choose photo") { pickPhoto() })
        root.addCard(photoBox)
        space(root, 16)

        root.addView(button("Send to watch") { sendPhoto() })
        space(root, 12)
        root.addView(
            label(
                "Streams over the bond Nothing X already made (channel key K): no second pairing. " +
                    "The Photo Stream app must be open on the watch; photos are fitted inside the " +
                    "round display before sending.",
                12f,
            ),
        )
    }

    // ---------- permissions and devices ----------

    private fun askPermissions() {
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1)
        }
    }

    @Suppress("MissingPermission")
    private fun deviceName(device: BluetoothDevice): String =
        runCatching { device.name }.getOrNull().orEmpty()

    @Suppress("MissingPermission")
    private fun refreshWatches() {
        try {
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter == null) {
                devices = emptyList()
                status.text = "Bluetooth is unavailable on this phone"
                return
            }
            if (!adapter.isEnabled) {
                devices = emptyList()
                status.text = "Turn on Bluetooth, then reopen the app"
                return
            }
            devices = adapter.bondedDevices.orEmpty()
                .sortedWith(
                    compareByDescending<BluetoothDevice> { deviceName(it).contains("watch", true) }
                        .thenBy { deviceName(it) }
                )
            selectedAddress = prefs.getString("watch", null)
            updateWatchSummary()
        } catch (e: SecurityException) {
            status.text = "Allow the Bluetooth permission, then reopen the app"
        } catch (e: Exception) {
            status.text = "Bluetooth error: " + (e.message ?: e.javaClass.simpleName)
        }
    }

    private fun updateWatchSummary() {
        val selected = devices.firstOrNull { it.address == selectedAddress }
        watchSummary.text = when {
            selected != null -> "Selected watch: " + (deviceName(selected).ifBlank { "Unknown" }) + " · " + selected.address
            selectedAddress != null -> "Saved watch is not bonded any more — choose it again"
            else -> "No watch selected. Pair it once in Nothing X first."
        }
    }

    @Suppress("MissingPermission")
    private fun chooseWatch() {
        if (devices.isEmpty()) {
            status.text = "No bonded devices. Pair the watch once through Nothing X first."
            return
        }
        val watchLike = devices.filter { deviceName(it).contains("watch", true) }
        val ordered = watchLike + devices.filterNot { deviceName(it).contains("watch", true) }
        val entries = ordered.mapIndexed { index, device ->
            val name = deviceName(device).ifBlank { "Unknown" }
            val tag = if (index < watchLike.size) "watch  " else "        "
            tag + name + "  ·  " + device.address
        }.toTypedArray()
        val preselect = ordered.indexOfFirst { it.address == selectedAddress }
        MaterialAlertDialogBuilder(this)
            .setTitle("Choose your watch")
            .setSingleChoiceItems(entries, preselect) { dialog, which ->
                selectedAddress = ordered[which].address
                prefs.edit().putString("watch", selectedAddress).apply()
                updateWatchSummary()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- photo ----------

    private fun pickPhoto() {
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
            },
            PICK_PHOTO,
        )
    }

    // ---------- send ----------

    @SuppressLint("MissingPermission")
    private fun sendPhoto() {
        val address = selectedAddress
        if (address == null) {
            status.text = "Choose your watch first"
            return
        }
        val bitmap = photo
        if (bitmap == null) {
            status.text = "Choose a photo first"
            return
        }
        if (sending) {
            status.text = "Already sending — one photo at a time"
            return
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) {
            status.text = "Bluetooth is unavailable"
            return
        }
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (e: Exception) {
            status.text = "Bad saved watch address"
            return
        }
        sending = true
        status.text = "Connecting to the watch…"

        scope.launch {
            val link = WatchLink(this@MainActivity, device)
            try {
                link.open()
                status.text = "Connected · checking the running app…"
                val slot = PhotoStream.runningSlot(link)
                    ?: error("No app is running — open Photo Stream on the watch first")
                status.text = "Photo Stream is running (slot " + slot + ") · converting…"
                val rgb = PhotoStream.rgb565(PhotoStream.pixels(bitmap))
                val messages = PhotoStream.messages(bitmap.width, bitmap.height, rgb)
                status.text = "Sending " + messages.size + " messages…"
                PhotoStream.send(link, messages) { sent, total ->
                    status.text = "Sending photo · " + sent + " / " + total
                }
                status.text = "Sent — the watch shows your photo"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status.text = "Send failed: " + (e.message ?: e.javaClass.simpleName)
            } finally {
                sending = false
                link.close()
            }
        }
    }

    companion object {
        private const val PICK_PHOTO = 12
    }
}

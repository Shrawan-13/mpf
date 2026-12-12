package dev.mpf.host

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View.MeasureSpec
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import android.util.Log
import com.facebook.yoga.YogaAlign
import com.facebook.yoga.YogaDisplay
import com.facebook.yoga.YogaEdge
import com.facebook.yoga.YogaFlexDirection
import com.facebook.yoga.YogaGutter
import com.facebook.yoga.YogaJustify
import com.facebook.yoga.YogaMeasureFunction
import com.facebook.yoga.YogaMeasureMode
import com.facebook.yoga.YogaMeasureOutput
import com.facebook.yoga.YogaConfig
import com.facebook.yoga.YogaConfigFactory
import com.facebook.yoga.YogaNode
import com.facebook.yoga.YogaNodeFactory
import com.facebook.yoga.YogaPositionType
import kotlin.math.roundToInt

/**
 * Native view host for mpf.ui (Step 2).
 *
 * Called from Lua (via the C bridge in mpf_runtime.c) on the UI thread:
 * createView / setProp* / setHandler / appendChild / removeChild /
 * destroyView / applyLayout / requestFrame. Events flow back through
 * NativeBridge.nativeEvent. Layout is Yoga (flexbox); leaf views
 * (Text/Button/TextInput/Image) provide a Yoga measure function that
 * measures the real Android view.
 *
 * Host types: View, Text, Button, TextInput, ScrollView, Image,
 * Modal, Sheet. Parent id 0 = the full-screen content container.
 * Modal/Sheet children attach to an overlay container (not Yoga flow).
 */
class UiHost(context: Context) : FrameLayout(context) {

    private sealed class Prop {
        data class Str(val v: String) : Prop()
        data class Num(val v: Double) : Prop()
        data class Bool(val v: Boolean) : Prop()
    }

    private val contentHost = FrameLayout(context)
    private val overlayHost = FrameLayout(context)

    private var nextId = 1
    private val views = HashMap<Int, View>()
    private val nodes = HashMap<Int, YogaNode>()
    private val parents = HashMap<Int, Int>()
    private val handlerKeys = HashSet<String>()
    private val suppressText = HashSet<Int>()
    private val textWatchers = HashMap<Int, TextWatcher>()

    // modal/sheet state
    private val modalContainers = HashMap<Int, FrameLayout>()
    private val modalContent = HashMap<Int, YogaViewGroup>()
    private val modalNodes = HashMap<Int, YogaNode>()
    private val modalAnim = HashMap<Int, String>()

    // scroll state
    private val scrollInner = HashMap<Int, YogaViewGroup>()
    private val scrollInnerNodes = HashMap<Int, YogaNode>()

    // visual state for (re)drawing backgrounds
    private val bgColors = HashMap<Int, Int>()
    private val borderRadii = HashMap<Int, Float>()
    private val borderWidths = HashMap<Int, Float>()
    private val borderColors = HashMap<Int, Int>()

    private var framePending = false
    private var fallbackView: TextView? = null

    /** Optional log sink set by the host activity (level, tag, message). */
    var onLog: ((level: String, tag: String, message: String) -> Unit)? = null

    fun logPrint(level: String, tag: String, message: String) {
        val prio = when (level) {
            "error" -> Log.ERROR
            "warn" -> Log.WARN
            else -> Log.INFO
        }
        Log.println(prio, "MPF-$tag", message)
        try {
            onLog?.invoke(level, tag, message)
        } catch (_: Exception) {
        }
    }

    init {
        // Belt and braces: MpfApplication normally runs first, but if a
        // custom Application replaced it, Yoga would fail in <clinit>.
        try {
            com.facebook.soloader.SoLoader.init(context, 0)
        } catch (_: Throwable) {
            // already initialized (or init race) — factory call will surface real errors
        }
        addView(contentHost, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(overlayHost, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        overlayHost.isClickable = false
        overlayHost.isFocusable = false
    }

    fun hasContent(): Boolean = contentHost.childCount > 0

    fun showFallbackText(text: String) {
        if (hasContent()) return
        val tv = fallbackView ?: TextView(context).also { fallbackView = it }
        tv.text = text
        tv.textSize = 20f
        tv.setTextColor(Color.parseColor("#111314"))
        val d = resources.displayMetrics.density
        tv.setPadding((24 * d).toInt(), (24 * d).toInt(), (24 * d).toInt(), (24 * d).toInt())
        if (tv.parent == null) {
            contentHost.addView(tv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
    }

    fun clearFallback() {
        fallbackView?.let { (it.parent as? ViewGroup)?.removeView(it) }
        fallbackView = null
    }

    // ---------------- Yoga layout group ----------------

    /**
     * RN-style inert container (mirrors ReactViewGroup): onLayout is a
     * no-op and requestLayout is a no-op — UiHost.applyLayout calculates
     * the Yoga tree once at the root and calls layout() on every view,
     * exactly like RN's UIManager. Android-driven relayout of these
     * groups caused the old layout-jump bugs.
     * wrapHeight groups (scroll/sheet contents) still measure themselves
     * by calculating their subtree, like shadow-node measure funcs.
     */
    inner class YogaViewGroup(
        val node: YogaNode,
        val wrapHeight: Boolean = false,
    ) : ViewGroup(context) {
        private val density: Float get() = resources.displayMetrics.density

        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            if (wrapHeight) {
                val w = MeasureSpec.getSize(widthSpec)
                val calcW = if (w > 0) w / density
                    else resources.displayMetrics.widthPixels / density
                Log.i(
                    "MPF-Scroll",
                    "wrap onMeasure wSpec=$w calcW=$calcW yogaChildren=${node.childCount} " +
                        "childCount=$childCount",
                )
                node.calculateLayout(calcW, Float.NaN)
                Log.i("MPF-Scroll", "wrap layoutHeight=${node.layoutHeight}")
                val computedHPx = (node.layoutHeight * density).roundToInt().coerceAtLeast(0)
                setMeasuredDimension(
                    resolveSize((calcW * density).roundToInt(), widthSpec),
                    resolveSize(computedHPx, heightSpec),
                )
            } else {
                setMeasuredDimension(
                    MeasureSpec.getSize(widthSpec),
                    MeasureSpec.getSize(heightSpec),
                )
            }
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            // No-op (RN ReactViewGroup pattern): UiHost.applyLayout set
            // every child's frame directly after the root calculation.
        }

        override fun requestLayout() {
            if (!wrapHeight) return // RN-style: only UiHost drives layout
            super.requestLayout()
        }
    }

    // ---------------- creation ----------------

    // Yoga units are points; with pointScaleFactor=density, Lua dp values
    // land as real dp on screen (previously treated as raw pixels).
    private val yogaConfig: YogaConfig by lazy {
        YogaConfigFactory.create().apply {
            setPointScaleFactor(resources.displayMetrics.density)
        }
    }

    private fun newNode(): YogaNode = YogaNodeFactory.create(yogaConfig)

    private fun leafMeasure(view: View): YogaMeasureFunction {
        return object : YogaMeasureFunction {
            override fun measure(
                node: YogaNode, width: Float, widthMode: YogaMeasureMode,
                height: Float, heightMode: YogaMeasureMode,
            ): Long {
                // Yoga passes points; Android measures pixels.
                val d = resources.displayMetrics.density
                val wSpec = when (widthMode) {
                    YogaMeasureMode.EXACTLY ->
                        MeasureSpec.makeMeasureSpec((width * d).roundToInt().coerceAtLeast(0), MeasureSpec.EXACTLY)
                    YogaMeasureMode.AT_MOST ->
                        MeasureSpec.makeMeasureSpec((width * d).roundToInt().coerceAtLeast(0), MeasureSpec.AT_MOST)
                    else -> MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                }
                val hSpec = when (heightMode) {
                    YogaMeasureMode.EXACTLY ->
                        MeasureSpec.makeMeasureSpec((height * d).roundToInt().coerceAtLeast(0), MeasureSpec.EXACTLY)
                    YogaMeasureMode.AT_MOST ->
                        MeasureSpec.makeMeasureSpec((height * d).roundToInt().coerceAtLeast(0), MeasureSpec.AT_MOST)
                    else -> MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                }
                view.measure(wSpec, hSpec)
                return YogaMeasureOutput.make(
                    view.measuredWidth / d, view.measuredHeight / d,
                )
            }
        }
    }

    fun createView(type: String): Int {
        try {
            return createViewBody(type)
        } catch (t: Throwable) {
            val m = "${t.javaClass.simpleName}: ${t.message ?: "(no message)"}"
            Log.e("MPF-UiHost", "createView($type) failed: $m", t)
            try {
                onLog?.invoke("error", "java", "createView($type): $m")
            } catch (_: Exception) {
            }
            throw t
        }
    }

    private fun createViewBody(type: String): Int {
        val id = nextId++
        val node = newNode()
        val view: View
        when (type) {
            "Text" -> {
                val tv = TextView(context)
                tv.setTextColor(Color.BLACK)
                node.setMeasureFunction(leafMeasure(tv))
                view = tv
            }
            "Button" -> {
                val b = Button(context)
                b.isAllCaps = false
                node.setMeasureFunction(leafMeasure(b))
                view = b
            }
            "TextInput" -> {
                val e = EditText(context)
                e.isSingleLine = false
                node.setMeasureFunction(leafMeasure(e))
                view = e
            }
            "Image" -> {
                val im = ImageView(context)
                im.scaleType = ImageView.ScaleType.CENTER_CROP
                node.setMeasureFunction(leafMeasure(im))
                view = im
            }
            "ScrollView" -> {
                val sv = ScrollView(context)
                val innerNode = newNode()
                val inner = YogaViewGroup(innerNode, wrapHeight = true)
                inner.id = -id // negative: not a Lua-addressable view
                sv.addView(inner, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                ))
                scrollInner[id] = inner
                scrollInnerNodes[id] = innerNode
                view = sv
            }
            "Modal", "Sheet" -> {
                val container = FrameLayout(context)
                val wrapper = FrameLayout(context)
                val contentNode = newNode()
                val content = YogaViewGroup(contentNode, wrapHeight = (type == "Sheet"))
                content.id = -id
                if (type == "Sheet") {
                    wrapper.addView(content, FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM,
                    ))
                } else {
                    wrapper.addView(content, FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
                    ))
                }
                container.addView(wrapper, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
                ))
                container.visibility = View.GONE
                modalContainers[id] = container
                modalContent[id] = content
                modalNodes[id] = contentNode
                modalAnim[id] = if (type == "Sheet") "slide" else "fade"
                view = container
                // modal node is NOT part of the Yoga flow; node kept for API symmetry
            }
            else -> {
                view = YogaViewGroup(node)
            }
        }
        view.id = id
        views[id] = view
        if (!modalContainers.containsKey(id)) {
            nodes[id] = node
        }
        return id
    }

    // ---------------- props ----------------

    fun setPropString(id: Int, key: String, value: String) = applyProp(id, key, Prop.Str(value))
    fun setPropNumber(id: Int, key: String, value: Double) = applyProp(id, key, Prop.Num(value))
    fun setPropBool(id: Int, key: String, value: Boolean) = applyProp(id, key, Prop.Bool(value))

    fun removeProp(id: Int, key: String) {
        val view = views[id] ?: return
        val node = nodes[id]
        when (key) {
            "text" -> if (view is TextView) view.text = ""
            "title" -> if (view is Button) view.text = ""
            "value" -> if (view is EditText) setTextGuarded(id, view, "")
            "placeholder" -> if (view is EditText) view.hint = null
            "opacity" -> view.alpha = 1f
            "backgroundColor" -> {
                bgColors.remove(id); refreshBackground(id)
            }
            "borderRadius" -> {
                borderRadii.remove(id); refreshBackground(id)
            }
            "visible" -> if (modalContainers.containsKey(id)) setModalVisible(id, false)
            "width" -> node?.setWidthAuto()
            "height" -> node?.setHeightAuto()
            "minWidth" -> node?.setMinWidth(0f)
            "minHeight" -> node?.setMinHeight(0f)
            "maxWidth" -> node?.setMaxWidth(Float.NaN)
            "maxHeight" -> node?.setMaxHeight(Float.NaN)
            "flexGrow" -> node?.setFlexGrow(0f)
            "flexShrink" -> node?.setFlexShrink(0f)
            "flexBasis" -> node?.setFlexBasisAuto()
            "display" -> node?.setDisplay(YogaDisplay.FLEX)
            else -> {
                // margin*/padding* reset to 0
                val m = edgeOf(key, "margin")
                val p = edgeOf(key, "padding")
                when {
                    m != null -> node?.setMargin(m, 0f)
                    p != null -> node?.setPadding(p, 0f)
                    key == "marginHorizontal" -> { node?.setMargin(YogaEdge.LEFT, 0f); node?.setMargin(YogaEdge.RIGHT, 0f) }
                    key == "marginVertical" -> { node?.setMargin(YogaEdge.TOP, 0f); node?.setMargin(YogaEdge.BOTTOM, 0f) }
                    key == "paddingHorizontal" -> { node?.setPadding(YogaEdge.LEFT, 0f); node?.setPadding(YogaEdge.RIGHT, 0f) }
                    key == "paddingVertical" -> { node?.setPadding(YogaEdge.TOP, 0f); node?.setPadding(YogaEdge.BOTTOM, 0f) }
                }
                view.requestLayout()
            }
        }
    }

    private fun edgeOf(key: String, prefix: String): YogaEdge? = when (key) {
        prefix -> YogaEdge.ALL
        "${prefix}Top" -> YogaEdge.TOP
        "${prefix}Bottom" -> YogaEdge.BOTTOM
        "${prefix}Left", "${prefix}Start" -> YogaEdge.LEFT
        "${prefix}Right", "${prefix}End" -> YogaEdge.RIGHT
        else -> null
    }

    private fun parseColor(s: String): Int = try {
        Color.parseColor(s)
    } catch (_: Exception) {
        Color.TRANSPARENT
    }

    private fun refreshBackground(id: Int) {
        val view = views[id] ?: return
        val color = bgColors[id]
        val radius = borderRadii[id]
        val borderWidth = borderWidths[id]
        if (color == null && radius == null && borderWidth == null) {
            view.setBackgroundColor(Color.TRANSPARENT)
            return
        }
        val d = resources.displayMetrics.density
        val drawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = (radius ?: 0f) * d
            // transparent fill when only a border was requested — a
            // border without backgroundColor must still draw
            setColor(color ?: Color.TRANSPARENT)
            if (borderWidth != null) {
                setStroke(
                    (borderWidth * d).roundToInt().coerceAtLeast(1),
                    borderColors[id] ?: Color.BLACK,
                )
            }
        }
        view.background = drawable
    }

    private fun setTextGuarded(id: Int, edit: EditText, value: String) {
        if (edit.text.toString() == value) return
        suppressText.add(id)
        try {
            edit.setText(value)
            edit.setSelection(value.length)
        } finally {
            suppressText.remove(id)
        }
    }

    private fun applySizeProp(node: YogaNode, key: String, prop: Prop) {
        val pct: Float? = (prop as? Prop.Str)?.v?.trim()?.takeIf { it.endsWith("%") }
            ?.dropLast(1)?.toFloatOrNull()
        val num: Float? = (prop as? Prop.Num)?.v?.toFloat()
        fun setF(
            plain: (Float) -> Unit, percent: (Float) -> Unit, auto: () -> Unit,
        ) {
            when {
                pct != null -> percent(pct)
                num != null -> plain(num)
                prop is Prop.Str && prop.v == "auto" -> auto()
            }
        }
        when (key) {
            "width" -> setF(node::setWidth, node::setWidthPercent, node::setWidthAuto)
            "height" -> setF(node::setHeight, node::setHeightPercent, node::setHeightAuto)
            "minWidth" -> setF(node::setMinWidth, node::setMinWidthPercent) { node.setMinWidth(0f) }
            "minHeight" -> setF(node::setMinHeight, node::setMinHeightPercent) { node.setMinHeight(0f) }
            "maxWidth" -> setF(node::setMaxWidth, node::setMaxWidthPercent) { node.setMaxWidth(Float.NaN) }
            "maxHeight" -> setF(node::setMaxHeight, node::setMaxHeightPercent) { node.setMaxHeight(Float.NaN) }
            "flexBasis" -> setF(node::setFlexBasis, node::setFlexBasisPercent, node::setFlexBasisAuto)
        }
    }

    private fun applyProp(id: Int, key: String, prop: Prop) {
        val view = views[id] ?: return
        val node = nodes[id]
        val numVal = (prop as? Prop.Num)?.v?.toFloat()
        val strVal = (prop as? Prop.Str)?.v

        // ---- Yoga size props ----
        if (key in setOf("width", "height", "minWidth", "minHeight", "maxWidth", "maxHeight", "flexBasis")) {
            node?.let { applySizeProp(it, key, prop) }
            view.requestLayout()
            return
        }
        // ---- Yoga margin/padding (number or %) ----
        val marginEdge = edgeOf(key, "margin")
        val paddingEdge = edgeOf(key, "padding")
        if (node != null && (marginEdge != null || paddingEdge != null)) {
            val pct = strVal?.trim()?.takeIf { it.endsWith("%") }?.dropLast(1)?.toFloatOrNull()
            if (marginEdge != null) {
                when {
                    pct != null -> node.setMarginPercent(marginEdge, pct)
                    numVal != null -> node.setMargin(marginEdge, numVal)
                }
            } else if (paddingEdge != null) {
                when {
                    pct != null -> node.setPaddingPercent(paddingEdge, pct)
                    numVal != null -> node.setPadding(paddingEdge, numVal)
                }
            }
            view.requestLayout()
            return
        }
        when (key) {
            "marginHorizontal" -> {
                node?.let {
                    if (numVal != null) { it.setMargin(YogaEdge.LEFT, numVal); it.setMargin(YogaEdge.RIGHT, numVal) }
                }
                view.requestLayout(); return
            }
            "marginVertical" -> {
                node?.let {
                    if (numVal != null) { it.setMargin(YogaEdge.TOP, numVal); it.setMargin(YogaEdge.BOTTOM, numVal) }
                }
                view.requestLayout(); return
            }
            "paddingHorizontal" -> {
                node?.let {
                    if (numVal != null) { it.setPadding(YogaEdge.LEFT, numVal); it.setPadding(YogaEdge.RIGHT, numVal) }
                }
                view.requestLayout(); return
            }
            "paddingVertical" -> {
                node?.let {
                    if (numVal != null) { it.setPadding(YogaEdge.TOP, numVal); it.setPadding(YogaEdge.BOTTOM, numVal) }
                }
                view.requestLayout(); return
            }
        }

        // ---- other Yoga props ----
        if (node != null) {
            when (key) {
                "flexDirection" -> strVal?.let {
                    runCatching { node.setFlexDirection(YogaFlexDirection.valueOf(it.uppercase())) }
                }
                "justifyContent" -> strVal?.let {
                    runCatching { node.setJustifyContent(YogaJustify.valueOf(it.uppercase())) }
                }
                "alignItems" -> strVal?.let {
                    runCatching { node.setAlignItems(YogaAlign.valueOf(it.uppercase())) }
                }
                "alignSelf" -> strVal?.let {
                    runCatching { node.setAlignSelf(YogaAlign.valueOf(it.uppercase())) }
                }
                "alignContent" -> strVal?.let {
                    runCatching { node.setAlignContent(YogaAlign.valueOf(it.uppercase())) }
                }
                "position" -> strVal?.let {
                    runCatching { node.setPositionType(YogaPositionType.valueOf(it.uppercase())) }
                }
                "display" -> node.setDisplay(
                    if (strVal == "none") YogaDisplay.NONE else YogaDisplay.FLEX,
                )
                "flex" -> numVal?.let { node.setFlexGrow(it) }
                "flexGrow" -> numVal?.let { node.setFlexGrow(it) }
                "flexShrink" -> numVal?.let { node.setFlexShrink(it) }
                "gap" -> numVal?.let { node.setGap(YogaGutter.ALL, it) }
                "rowGap" -> numVal?.let { node.setGap(YogaGutter.ROW, it) }
                "columnGap" -> numVal?.let { node.setGap(YogaGutter.COLUMN, it) }
                "top" -> numVal?.let { node.setPosition(YogaEdge.TOP, it) }
                "bottom" -> numVal?.let { node.setPosition(YogaEdge.BOTTOM, it) }
                "left" -> numVal?.let { node.setPosition(YogaEdge.LEFT, it) }
                "right" -> numVal?.let { node.setPosition(YogaEdge.RIGHT, it) }
            }
        }

        // ---- visual / view props ----
        when (key) {
            "backgroundColor" -> {
                if (strVal != null) {
                    bgColors[id] = parseColor(strVal)
                    refreshBackground(id)
                }
            }
            "borderRadius" -> {
                numVal?.let { borderRadii[id] = it; refreshBackground(id) }
            }
            "borderWidth" -> {
                numVal?.let { borderWidths[id] = it; refreshBackground(id) }
            }
            "borderColor" -> {
                if (strVal != null) { borderColors[id] = parseColor(strVal); refreshBackground(id) }
            }
            "opacity" -> numVal?.let { view.alpha = it.coerceIn(0f, 1f) }
            "color" -> {
                if (strVal != null && view is TextView) view.setTextColor(parseColor(strVal))
            }
            "fontSize" -> {
                if (numVal != null && view is TextView) view.textSize = numVal
            }
            "fontWeight" -> {
                if (view is TextView) {
                    val style = if (strVal == "bold" || strVal == "600" || strVal == "700") {
                        Typeface.BOLD
                    } else {
                        Typeface.NORMAL
                    }
                    view.setTypeface(view.typeface, style)
                }
            }
            "textAlign" -> {
                if (view is TextView) {
                    view.gravity = when (strVal) {
                        "center" -> Gravity.CENTER_HORIZONTAL
                        "right" -> Gravity.END
                        else -> Gravity.START
                    }
                }
            }
            "text" -> if (view is TextView && strVal != null) view.text = strVal
            "title" -> if (view is Button && strVal != null) view.text = strVal
            "value" -> if (view is EditText && strVal != null) setTextGuarded(id, view, strVal)
            "placeholder" -> if (view is EditText && strVal != null) view.hint = strVal
            "editable" -> if (view is EditText && prop is Prop.Bool) {
                view.isEnabled = prop.v
                view.isFocusable = prop.v
            }
            "numberOfLines" -> if (view is TextView && numVal != null) {
                view.maxLines = numVal.toInt().coerceAtLeast(1)
            }
            "source" -> if (view is ImageView && strVal != null) loadImage(view, strVal)
            "resizeMode" -> if (view is ImageView && strVal != null) {
                view.scaleType = when (strVal) {
                    "contain" -> ImageView.ScaleType.FIT_CENTER
                    "stretch" -> ImageView.ScaleType.FIT_XY
                    "center" -> ImageView.ScaleType.CENTER
                    else -> ImageView.ScaleType.CENTER_CROP
                }
            }
            "visible" -> {
                if (modalContainers.containsKey(id) && prop is Prop.Bool) {
                    setModalVisible(id, prop.v)
                } else if (prop is Prop.Bool) {
                    view.visibility = if (prop.v) View.VISIBLE else View.GONE
                }
            }
            "animationType" -> if (strVal != null) modalAnim[id] = strVal
        }
        view.requestLayout()
    }

    private fun loadImage(view: ImageView, source: String) {
        if (source.startsWith("http://") || source.startsWith("https://")) {
            Thread {
                try {
                    val bmp = BitmapFactory.decodeStream(java.net.URL(source).openStream())
                    post { view.setImageBitmap(bmp) }
                } catch (_: Exception) {
                }
            }.start()
        } else {
            try {
                if (source.startsWith("content://") || source.startsWith("file://")) {
                    val uri = Uri.parse(source)
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        view.setImageBitmap(BitmapFactory.decodeStream(input))
                    }
                } else {
                    val bmp = BitmapFactory.decodeFile(source)
                    if (bmp != null) view.setImageBitmap(bmp)
                }
            } catch (_: Exception) {
            }
        }
    }

    // ---------------- modal/sheet ----------------

    private fun setModalVisible(id: Int, visible: Boolean) {
        val container = modalContainers[id] ?: return
        if (!visible) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE
        when (modalAnim[id] ?: "fade") {
            "fade" -> {
                container.alpha = 0f
                container.animate().alpha(1f).setDuration(220).start()
            }
            "none" -> container.alpha = 1f
            else -> { // slide
                container.post {
                    val h = container.height.takeIf { it > 0 } ?: dp(600)
                    container.translationY = h.toFloat()
                    container.animate().translationY(0f).setDuration(260).start()
                }
            }
        }
        modalContent[id]?.requestLayout()
    }

    // ---------------- events ----------------

    fun setHandler(id: Int, event: String) {
        val dedupKey = "$id:$event"
        if (!handlerKeys.add(dedupKey)) return
        val view = views[id] ?: return
        when (event) {
            "press" -> view.setOnClickListener {
                NativeBridge.nativeEvent(id, "press", "")
            }
            "changeText" -> {
                if (view is EditText) {
                    val watcher = object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                        override fun afterTextChanged(s: Editable?) {
                            if (!suppressText.contains(id)) {
                                NativeBridge.nativeEvent(id, "changeText", s?.toString() ?: "")
                            }
                        }
                    }
                    view.addTextChangedListener(watcher)
                    textWatchers[id] = watcher
                }
            }
            "focus", "blur" -> view.setOnFocusChangeListener { _, hasFocus ->
                NativeBridge.nativeEvent(id, if (hasFocus) "focus" else "blur", "")
            }
            "submit" -> {
                if (view is EditText) {
                    view.setOnEditorActionListener { v, actionId, _ ->
                        if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE ||
                            actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND ||
                            actionId == android.view.inputmethod.EditorInfo.IME_ACTION_UNSPECIFIED
                        ) {
                            NativeBridge.nativeEvent(id, "submit", v.text.toString())
                            true
                        } else false
                    }
                }
            }
        }
    }

    // ---------------- tree ops ----------------

    private fun yogaParentOf(parentId: Int): YogaNode? = when {
        parentId == 0 -> null
        scrollInnerNodes.containsKey(parentId) -> scrollInnerNodes[parentId]
        modalNodes.containsKey(parentId) -> modalNodes[parentId]
        else -> nodes[parentId]
    }

    private fun androidParentOf(parentId: Int): ViewGroup? = when {
        parentId == 0 -> contentHost
        scrollInner.containsKey(parentId) -> scrollInner[parentId]
        modalContent.containsKey(parentId) -> modalContent[parentId]
        else -> views[parentId] as? ViewGroup
    }

    fun appendChild(parentId: Int, childId: Int) {
        val childView = views[childId] ?: return
        // detach from previous parent first (reparent / reorder)
        (childView.parent as? ViewGroup)?.removeView(childView)
        parents[childId]?.let { oldParent ->
            val oldNode = yogaParentOf(oldParent)
            val childNode = nodes[childId]
            if (oldNode != null && childNode != null) {
                val idx = oldNode.indexOf(childNode)
                if (idx >= 0) oldNode.removeChildAt(idx)
            }
        }

        val isModal = modalContainers.containsKey(childId)
        val target: ViewGroup = if (isModal) {
            overlayHost
        } else {
            androidParentOf(parentId)
        } ?: return
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
        )
        if (target !== overlayHost) {
            // inside Yoga groups/scroll/modal content we want wrap sizes
            if (target === contentHost) {
                // root element fills the screen
            } else {
                lp.width = LayoutParams.WRAP_CONTENT
                lp.height = LayoutParams.WRAP_CONTENT
            }
        }
        target.addView(childView, lp)
        parents[childId] = parentId

        if (!isModal) {
            val parentNode = yogaParentOf(parentId)
            val childNode = nodes[childId]
            if (parentNode != null && childNode != null) {
                parentNode.addChildAt(childNode, parentNode.childCount)
            }
        }
        target.requestLayout()
    }

    fun removeChild(parentId: Int, childId: Int) {
        val childView = views[childId] ?: return
        (childView.parent as? ViewGroup)?.removeView(childView)
        val parentNode = yogaParentOf(parentId)
        val childNode = nodes[childId]
        if (parentNode != null && childNode != null) {
            val idx = parentNode.indexOf(childNode)
            if (idx >= 0) parentNode.removeChildAt(idx)
        }
        if (parents[childId] == parentId) parents.remove(childId)
    }

    fun destroyView(id: Int) {
        val view = views.remove(id) ?: modalContainers.remove(id) ?: return
        (view.parent as? ViewGroup)?.removeView(view)
        val parentId = parents.remove(id)
        if (parentId != null) {
            val parentNode = yogaParentOf(parentId)
            val childNode = nodes[id]
            if (parentNode != null && childNode != null) {
                val idx = parentNode.indexOf(childNode)
                if (idx >= 0) parentNode.removeChildAt(idx)
            }
        }
        nodes.remove(id)
        modalContainers.remove(id)
        modalContent.remove(id)
        modalNodes.remove(id)
        modalAnim.remove(id)
        scrollInner.remove(id)
        scrollInnerNodes.remove(id)
        textWatchers.remove(id)?.let { w ->
            (view as? EditText)?.removeTextChangedListener(w)
        }
        handlerKeys.removeAll { it.startsWith("$id:") }
        bgColors.remove(id); borderRadii.remove(id); borderWidths.remove(id); borderColors.remove(id)
        suppressText.remove(id)
    }

    private var lastRootId: Int = -1
    private val densityF: Float get() = resources.displayMetrics.density

    /**
     * RN-model layout pass: calculate the Yoga tree ONCE at the root and
     * call layout() on every view with the resulting frames. Groups
     * themselves never calculate (their onLayout/requestLayout are
     * no-ops, like ReactViewGroup). Called from Lua after every render,
     * and again from onSizeChanged once the host actually has a size
     * (first render usually happens before first layout).
     */
    fun applyLayout(rootId: Int) {
        clearFallback()
        lastRootId = rootId
        applyLayoutInternal()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) applyLayoutInternal()
    }

    private fun applyLayoutInternal() {
        val rootId = lastRootId
        if (rootId < 0) return
        val rootView = views[rootId] ?: return
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val d = densityF
        val rootNode = nodes[rootId]
        if (rootNode != null) {
            rootNode.calculateLayout(w / d, h / d)
            if (rootView is YogaViewGroup) {
                applyFrames(rootView, rootNode)
            } else {
                rootView.layout(0, 0, w, h)
            }
        }
        // scroll contents (separate Yoga trees, height wraps content)
        for ((sid, inner) in scrollInner) {
            val sv = views[sid] ?: continue
            val n = scrollInnerNodes[sid] ?: continue
            val iw = sv.width
            Log.i(
                "MPF-Scroll",
                "apply sid=$sid svW=$iw svH=${sv.height} innerChildren=${inner.childCount} " +
                    "yogaChildren=${n.childCount} innerMeasuredH=${inner.measuredHeight} innerH=${inner.height}",
            )
            if (iw <= 0) continue
            n.calculateLayout(iw / d, Float.NaN)
            Log.i("MPF-Scroll", "after calc layoutHeight=${n.layoutHeight}")
            inner.measure(
                MeasureSpec.makeMeasureSpec(iw, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(
                    (n.layoutHeight * d).roundToInt().coerceAtLeast(0), MeasureSpec.EXACTLY,
                ),
            )
            applyFrames(inner, n)
            inner.requestLayout()
        }
        // modal/sheet contents
        for ((mid, content) in modalContent) {
            val cont = modalContainers[mid] ?: continue
            if (cont.visibility != View.VISIBLE) continue
            val mn = modalNodes[mid] ?: continue
            val cw = cont.width
            val ch = cont.height
            if (cw <= 0 || ch <= 0) continue
            if (content.wrapHeight) {
                mn.calculateLayout(cw / d, Float.NaN)
                content.measure(
                    MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(
                        (mn.layoutHeight * d).roundToInt().coerceAtLeast(0), MeasureSpec.EXACTLY,
                    ),
                )
            } else {
                mn.calculateLayout(cw / d, ch / d)
                content.measure(
                    MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY),
                )
            }
            applyFrames(content, mn)
        }
    }

    private fun applyFrames(group: ViewGroup, node: YogaNode) {
        val d = densityF
        for (i in 0 until node.childCount) {
            val childNode = node.getChildAt(i)
            val child = group.getChildAt(i) ?: continue
            val l = (childNode.layoutX * d).roundToInt()
            val t = (childNode.layoutY * d).roundToInt()
            val cw = (childNode.layoutWidth * d).roundToInt().coerceAtLeast(0)
            val ch = (childNode.layoutHeight * d).roundToInt().coerceAtLeast(0)
            // RN's UIManager measures every shadow view before laying it
            // out; without this, containers like ScrollView never measure
            // their (Yoga) children and their content collapses to 0.
            child.measure(
                MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY),
            )
            child.layout(l, t, l + cw, t + ch)
            if (child is YogaViewGroup) {
                applyFrames(child, childNode)
            }
            val inner = scrollInner[child.id]
            val innerNode = scrollInnerNodes[child.id]
            if (inner != null && innerNode != null) {
                innerNode.calculateLayout(childNode.layoutWidth, Float.NaN)
                applyFrames(inner, innerNode)
                inner.requestLayout()
            }
        }
    }

    fun requestFrame() {
        if (framePending) return
        framePending = true
        Choreographer.getInstance().postFrameCallback { frameTimeNanos ->
            framePending = false
            NativeBridge.nativeFrame(frameTimeNanos / 1_000_000.0)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

}

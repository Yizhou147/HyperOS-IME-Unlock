package com.xposed.miuiime

import android.content.Context
import android.inputmethodservice.InputMethodService
import android.os.Binder
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import com.github.kyuubiran.ezxhelper.init.EzXHelperInit
import com.github.kyuubiran.ezxhelper.utils.Log
import com.github.kyuubiran.ezxhelper.utils.findAllMethods
import com.github.kyuubiran.ezxhelper.utils.findMethod
import com.github.kyuubiran.ezxhelper.utils.getObjectAs
import com.github.kyuubiran.ezxhelper.utils.getStaticObject
import com.github.kyuubiran.ezxhelper.utils.hookAfter
import com.github.kyuubiran.ezxhelper.utils.hookBefore
import com.github.kyuubiran.ezxhelper.utils.hookReplace
import com.github.kyuubiran.ezxhelper.utils.hookReturnConstant
import com.github.kyuubiran.ezxhelper.utils.invokeMethodAuto
import com.github.kyuubiran.ezxhelper.utils.invokeMethodAutoAs
import com.github.kyuubiran.ezxhelper.utils.invokeStaticMethodAuto
import com.github.kyuubiran.ezxhelper.utils.loadClassOrNull
import com.github.kyuubiran.ezxhelper.utils.putStaticObject
import com.github.kyuubiran.ezxhelper.utils.sameAs
import dalvik.system.BaseDexClassLoader
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.callbacks.XC_LoadPackage
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Modifier
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

private const val TAG = "miuiime"

/** 在输入法子树里找"自留导航栏 padding"容器的层数上限与尾部真空判定容差 */
private const val NAV_PADDING_MAX_DEPTH = 6
private const val NAV_PADDING_TOLERANCE = 2

class MainHook : IXposedHookLoadPackage {
    private val miuiImeList: List<String> = listOf(
        "com.iflytek.inputmethod.miui",
        "com.sohu.inputmethod.sogou.xiaomi",
        "com.baidu.input_mi",
        "com.miui.catcherpatch",
        "com.xiaomi.type",
    )
    private val monitoredImeInputFrames = Collections.newSetFromMap(WeakHashMap<ViewGroup, Boolean>())
    private val originalImeContentBottomPaddings = WeakHashMap<View, Int>()
    private val originalFullscreenAreaHeights = WeakHashMap<ViewGroup, IntArray>()
    private val adjustedImeContentViews = WeakHashMap<ViewGroup, WeakReference<View>>()
    private val adjustedNavPaddingViews = WeakHashMap<ViewGroup, WeakReference<View>>()
    private val originalNavPaddingBottoms = WeakHashMap<View, Int>()
    private val miuiBottomFrameViews = WeakHashMap<
        ViewGroup,
        Triple<WeakReference<ViewGroup>, WeakReference<View>, WeakReference<View>>
    >()
    private var navBarColor: Int? = null

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        // 检查是否支持全面屏优化
        if (PropertyUtils["ro.miui.support_miui_ime_bottom", "0"] != "1") return
        EzXHelperInit.initHandleLoadPackage(lpparam)
        EzXHelperInit.setLogTag(TAG)
        Log.i("miuiime is supported")

        when (lpparam.packageName) {
            "android" -> startPermissionHook()
            "com.miui.phrase" -> startPackageValidationHook(lpparam)
            else -> startHook(lpparam)
        }
    }

    private fun startHook(lpparam: XC_LoadPackage.LoadPackageParam) {
        // 检查是否为小米定制输入法
        val isNonCustomize = !miuiImeList.contains(lpparam.packageName)
        if (isNonCustomize) {
            hookImeWindowEdgeToEdge()
            hookDiag()
            val sInputMethodServiceInjector =
                loadClassOrNull("android.inputmethodservice.InputMethodServiceInjector")
                    ?: loadClassOrNull("android.inputmethodservice.InputMethodServiceStubImpl")

            sInputMethodServiceInjector?.also {
                hookSIsImeSupport(it)
                hookIsXiaoAiEnable(it)
                setPhraseBgColor(it)
            } ?: Log.e("Failed:Class not found: InputMethodServiceInjector")
        }

        hookDeleteNotSupportIme(
            "android.inputmethodservice.InputMethodServiceInjector\$MiuiSwitchInputMethodListener",
            lpparam.classLoader
        )

        // 获取常用语的ClassLoader
        findMethod("android.inputmethodservice.InputMethodModuleManager") {
            name == "loadDex" && parameterTypes.sameAs(ClassLoader::class.java, String::class.java)
        }.hookBefore { param ->
            val loader = param.args[0] as ClassLoader
            val dexPath = param.args[1] as String
            // 系统原始逻辑，若已加载dex则直接返回，避免重复hook
            if (loader !is BaseDexClassLoader) throw NoSuchMethodException("addDexPath method not found.")
            runCatching {
                Class.forName("com.miui.inputmethod.InputMethodBottomManager", true, loader)
                param.result = null
                return@hookBefore
            }
            loader.invokeMethodAuto("addDexPath", dexPath)

            hookDeleteNotSupportIme(
                "com.miui.inputmethod.InputMethodBottomManager\$MiuiSwitchInputMethodListener",
                loader
            )
            loadClassOrNull(
                "com.miui.inputmethod.InputMethodBottomManager",
                loader
            )?.also {
                if (isNonCustomize) {
                    hookSIsImeSupport(it)
                    hookIsXiaoAiEnable(it)
                    hookMiuiBottomInsetCompatibility(it)
                }

                // 针对A11的修复切换输入法列表
                it.getDeclaredMethod("getSupportIme").hookReplace { _ ->
                    it.getStaticObject("sBottomViewHelper")
                        .getObjectAs<InputMethodManager>("mImm").enabledInputMethodList
                }
            } ?: Log.e("Failed:Class not found: com.miui.inputmethod.InputMethodBottomManager")
            param.result = null
        }

        Log.i("Hook MIUI IME Done!")
    }

    /**
     * 跳过包名检查，直接开启输入法优化
     *
     * @param clazz 声明或继承字段的类
     */
    private fun hookSIsImeSupport(clazz: Class<*>) {
        kotlin.runCatching {
            clazz.putStaticObject("sIsImeSupport", 1)
            Log.i("Success:Hook field sIsImeSupport")
        }.onFailure {
            Log.i("Failed:Hook field sIsImeSupport")
            Log.i(it)
        }
        // 切换输入法（含系统安全键盘）会在同一进程内销毁并重建输入法服务。此时承载
        // IMEBottomManager 的 dex/class 已经加载过，载入流程中"已加载就早退"的分支
        // 不会再置位支持状态，而 onDestroy 又会把 sIsImeSupport 重置为 -1，
        // 结果底栏不再添加、键盘贴底。因而在读取端兜住：让 isImeSupport() 恒为 true。
        kotlin.runCatching {
            findAllMethods(clazz) {
                name == "isImeSupport" && returnType == Boolean::class.javaPrimitiveType
            }.hookReturnConstant(true)
            Log.i("Success:Hook method isImeSupport")
        }.onFailure {
            Log.i("Failed:Hook method isImeSupport")
            Log.i(it)
        }
    }

    /**
     * 小爱语音输入按钮失效修复
     *
     * @param clazz 声明或继承方法的类
     */
    private fun hookIsXiaoAiEnable(clazz: Class<*>) {
        kotlin.runCatching {
            clazz.getMethod("isXiaoAiEnable").hookReturnConstant(false)
        }.onFailure {
            Log.i("Failed:Hook method isXiaoAiEnable")
            Log.i(it)
        }
    }

    /**
     * 在适当的时机修改抬高区域背景颜色
     *
     * @param clazz 声明或继承字段的类
     */
    private fun setPhraseBgColor(clazz: Class<*>) {
        kotlin.runCatching {
            // 导航栏颜色被设置后, 将颜色存储起来并传递给常用语
            findMethod("com.android.internal.policy.PhoneWindow") {
                name == "setNavigationBarColor" && parameterTypes.sameAs(Int::class.java)
            }.hookAfter { param ->
                if (param.args[0] == 0) return@hookAfter

                navBarColor = param.args[0] as Int
                customizeBottomViewColor(clazz)
            }

            // 当常用语被创建后, 将背景颜色设置为存储的导航栏颜色
            clazz.findMethod { name == "addMiuiBottomView" }.hookAfter {
                customizeBottomViewColor(clazz)
            }
        }.onFailure {
            Log.i("Failed to set the color of the MiuiBottomView")
            Log.i(it)
        }
    }

    /**
     * 将导航栏颜色赋值给输入法优化的底图
     *
     * @param clazz 声明或继承字段的类
     */
    private fun customizeBottomViewColor(clazz: Class<*>) {
        navBarColor?.let {
            val color = -0x1 - it
            clazz.invokeStaticMethodAuto(
                "customizeBottomViewColor",
                true, navBarColor, color or -0x1000000, color or 0x66000000
            )
        }
    }

    /**
     * 针对A10的修复切换输入法列表
     *
     * @param className 声明或继承方法的类的名称
     */
    private fun hookDeleteNotSupportIme(className: String, classLoader: ClassLoader) {
        kotlin.runCatching {
            findMethod(className, classLoader) { name == "deleteNotSupportIme" }
                .hookReturnConstant(null)
        }.onFailure {
            Log.i("Failed:Hook method deleteNotSupportIme")
            Log.i(it)
        }
    }

    private fun hookDiag() {
        if (!Diag.enabled) return
        kotlin.runCatching {
            val ims = loadClassOrNull("android.inputmethodservice.InputMethodService")
                ?: return
            Diag.findDeclared(ims, "onCreate")?.let { m ->
                m.hookAfter { param ->
                    (param.thisObject as? Context)?.let { Diag.init(it) }
                    Diag.dumpLine("onCreate ${param.thisObject.javaClass.name}" +
                        "@${System.identityHashCode(param.thisObject)}")
                }
            }
            ims.declaredMethods.firstOrNull { it.name == "onWindowShown" }?.let { m ->
                m.isAccessible = true
                m.hookAfter { param ->
                    val service = param.thisObject as? InputMethodService ?: return@hookAfter
                    Diag.init(service)
                    runCatching {
                        val decor = service.window?.window?.decorView
                        Diag.dump("windowShown", decor, throttleMs = 250)
                        Diag.dumpLine("windowShown frame=" +
                            runCatching { service.window?.window?.decorView?.let { d ->
                                val loc = IntArray(2); d.getLocationOnScreen(loc)
                                "${loc[0]},${loc[1]} ${d.width}x${d.height}"
                            } })
                    }
                }
            }
            ims.declaredMethods.firstOrNull { it.name == "onComputeInsets" }?.let { m ->
                m.isAccessible = true
                m.hookAfter { param ->
                    val insets = param.args[0]
                    val fields = buildString {
                        insets.javaClass.declaredFields.forEach { f ->
                            f.isAccessible = true
                            val v = runCatching { f.get(insets) }.getOrNull()
                            if (v is Int || v is android.graphics.Rect) {
                                append(f.name).append('=').append(v).append(' ')
                            }
                        }
                    }
                    Diag.dumpLine("onComputeInsets $fields")
                }
            }
        }.onFailure {
            Diag.dumpLine("hookDiag failed: $it")
        }
    }

    /**
     * 让输入法窗口 edge-to-edge。
     *
     * Android 15+ 上 targetSdk<35 的应用窗口不是 edge-to-edge：系统会给 DecorView 的内容
     * 容器设 marginBottom = 导航栏高度，并保留一块可见的 navigationBarBackground。普通应用
     * 没问题，但输入法不同——MIUI 全面屏优化要求内容区一直延伸到屏幕底部，由 MIUI 底栏占据
     * 导航栏位置。内容区被系统收缩后 MIUI 底栏会整体抬高：实测搜狗官方版（targetSdk=30）
     * 底栏离屏幕底 203px = 内容容器 marginBottom 65 + 底栏自身 bottomMargin 138。
     *
     * 微信输入法（targetSdk 35）自身就是 edge-to-edge，所以没有这个问题。
     */
    private fun hookImeWindowEdgeToEdge() {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        kotlin.runCatching {
            val ims = loadClassOrNull("android.inputmethodservice.InputMethodService")
                ?: error("Failed to load InputMethodService")
            listOf("onCreate", "onWindowShown").forEach { name ->
                ims.declaredMethods.firstOrNull { it.name == name }?.let { method ->
                    method.isAccessible = true
                    method.hookAfter { param ->
                        kotlin.runCatching {
                            val service = param.thisObject as? InputMethodService
                                ?: return@runCatching
                            // InputMethodService.getWindow() 返回 Dialog，再取一层才是 Window
                            service.window?.window?.setDecorFitsSystemWindows(false)
                        }
                    }
                }
            }
        }.onFailure {
            Log.i("Failed:Hook IME window edge-to-edge")
            Log.i(it)
        }
    }

    /**
     * 兜底补偿：若输入法窗口仍未铺到屏幕底部（系统对 legacy 应用强制收缩内容区，
     * 上面的 setDecorFitsSystemWindows 不生效时），手动把这三处修正回来：
     *   - MIUI 底栏自身的 bottomMargin 归零
     *   - DecorView 内容容器的 bottomMargin 归零（内容区延伸到底部）
     *   - 隐藏 navigationBarBackground（否则它会盖住延伸下来的底栏）
     *
     * 只在底栏确实没到 DecorView 底部时执行，正常输入法（如微信）不会进入该分支。
     */
    private fun compensateLegacyWindowInsets(rootView: View, bottomArea: View) {
        val decor = rootView.rootView ?: return
        if (!bottomArea.isShown || decor.height <= 0) return
        // 键盘收起/服务切换的过渡态里，底栏会塌缩到窗口顶部（height=0 但仍 isShown），
        // 此时不能当作"底栏没贴底"去清 margin，否则窗口被撑满而内容仍是旧几何，底栏反而离底。
        val navigationInset = decor.rootWindowInsets
            ?.getInsets(WindowInsets.Type.navigationBars())?.bottom ?: 0
        if (navigationInset <= 0 || bottomArea.height < navigationInset) return
        val decorLoc = IntArray(2)
        val bottomLoc = IntArray(2)
        decor.getLocationOnScreen(decorLoc)
        bottomArea.getLocationOnScreen(bottomLoc)
        if (bottomLoc[1] + bottomArea.height >= decorLoc[1] + decor.height) return

        Diag.dumpLine("compensate: bottomBottom=${bottomLoc[1] + bottomArea.height} " +
            "decorBottom=${decorLoc[1] + decor.height} -> 执行补偿")
        (bottomArea.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            if (lp.bottomMargin != 0) {
                lp.bottomMargin = 0
                bottomArea.layoutParams = lp
            }
        }
        if (decor is ViewGroup) {
            for (i in 0 until decor.childCount) {
                val child = decor.getChildAt(i)
                if (idName(child) == "navigationBarBackground") {
                    if (child.visibility != View.GONE) child.visibility = View.GONE
                    continue
                }
                val lp = child.layoutParams as? ViewGroup.MarginLayoutParams ?: continue
                if (lp.bottomMargin > 0) {
                    lp.bottomMargin = 0
                    child.layoutParams = lp
                }
            }
        }
    }

    /**
     * 修复部分输入法全面屏优化后键盘异常增高的问题
     *
     * 解锁全面屏优化后，MIUI 会把输入法窗口的可用区域扩展到屏幕底部（含导航栏），
     * 并在底部叠加 MIUI 底栏。部分输入法（如微信输入法 3.5.2、Gboard）会把内容视图
     * 填满整个 inputFrame，导致键盘内容顶入底栏/导航栏区域，键盘看起来异常增高。
     *
     * 这里检测该情况后，将内容视图底部 padding 减去导航栏 inset，同时把
     * fullscreenArea 高度加回导航栏 inset，把被顶高的空间让还给 MIUI 底栏。
     *
     * @param clazz com.miui.inputmethod.InputMethodBottomManager
     */
    private fun hookMiuiBottomInsetCompatibility(clazz: Class<*>) {
        kotlin.runCatching {
            clazz.findMethod {
                name == "addMiuiBottomView" &&
                    Modifier.isStatic(modifiers) &&
                    parameterTypes.size >= 6 &&
                    Context::class.java.isAssignableFrom(parameterTypes[0]) &&
                    LayoutInflater::class.java.isAssignableFrom(parameterTypes[1]) &&
                    ViewGroup::class.java.isAssignableFrom(parameterTypes[2]) &&
                    ViewGroup::class.java.isAssignableFrom(parameterTypes[3]) &&
                    View::class.java.isAssignableFrom(parameterTypes[4]) &&
                    View::class.java.isAssignableFrom(parameterTypes[5])
            }.hookAfter { param ->
                val fullscreenArea = param.args.getOrNull(2) as? ViewGroup ?: return@hookAfter
                val inputFrame = param.args.getOrNull(3) as? ViewGroup ?: return@hookAfter
                val rootView = param.args.getOrNull(4) as? View ?: return@hookAfter
                val bottomArea = param.args.getOrNull(5) as? View ?: return@hookAfter
                registerMiuiBottomFrame(fullscreenArea, inputFrame, rootView, bottomArea)
            }
        }.onFailure {
            Log.i("Failed:Hook MIUI bottom inset compatibility")
            Log.i(it)
        }

        clazz.declaredMethods
            .filter {
                it.name == "onWindowShown" || it.name == "changeViewForMiuiBottom" ||
                    it.name == "onDestroy"
            }
            .forEach { method ->
                kotlin.runCatching {
                    method.isAccessible = true
                    method.hookAfter { param ->
                        Diag.dumpLine("manager.${method.name} helper@${System.identityHashCode(param.thisObject)}")
                        reconcileCurrentImeFrame(clazz)
                    }
                }.onFailure {
                    Log.i("Failed:Hook MIUI bottom inset lifecycle method ${method.name}")
                    Log.i(it)
                }
            }
    }

    private fun registerMiuiBottomFrame(
        fullscreenArea: ViewGroup,
        inputFrame: ViewGroup,
        rootView: View,
        bottomArea: View
    ) {
        miuiBottomFrameViews[inputFrame] = Triple(
            WeakReference(fullscreenArea),
            WeakReference(rootView),
            WeakReference(bottomArea)
        )
        if (monitoredImeInputFrames.add(inputFrame)) {
            inputFrame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                reconcileMiuiBottomFrame(inputFrame)
            }
        }
        inputFrame.post { reconcileMiuiBottomFrame(inputFrame) }
        Diag.dumpLine("register: fs=${System.identityHashCode(fullscreenArea)} " +
            "fsH=${fullscreenArea.layoutParams?.height} if=${System.identityHashCode(inputFrame)} " +
            "bottom=${System.identityHashCode(bottomArea)} bottomH=${bottomArea.height} " +
            "bottomMB=${(bottomArea.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin}")
        listOf(400L, 1200L, 2500L).forEach { delay ->
            inputFrame.postDelayed({
                Diag.dump("register+$delay", rootView.rootView)
            }, delay)
        }
    }

    private fun reconcileCurrentImeFrame(clazz: Class<*>) {
        Diag.dumpManagerFields("reconcileCurrent", clazz)
        val currentInputFrame = kotlin.runCatching {
            clazz.getStaticObject("sBottomViewHelper")
                .getObjectAs<ViewGroup>("mInputFrame")
        }.getOrNull()
        val inputFrames = currentInputFrame?.let(::listOf)
            ?: miuiBottomFrameViews.keys.toList()
        inputFrames.forEach { inputFrame ->
            inputFrame.post { reconcileMiuiBottomFrame(inputFrame) }
            inputFrame.postDelayed({ reconcileMiuiBottomFrame(inputFrame) }, 100L)
        }
    }

    /**
     * legacy 输入法窗口被 edge-to-edge 化后 DecorView 变高，但 MIUI 给
     * fullscreenArea 的是固定高度（w=0），多出来的余量落在底栏下方 = 底栏离底。
     * 受支持的输入法（如微信键盘）里 MIUI 自己就是 weight=1.0，这里对齐：
     * 仅当确实存在余量且当前 weight 为 0 时设置。
     */
    private fun giveFullscreenAreaSlackWeight(fullscreenArea: ViewGroup, bottomArea: View) {
        val lp = fullscreenArea.layoutParams as? LinearLayout.LayoutParams ?: return
        if (lp.weight > 0f) return
        val parent = fullscreenArea.parent as? ViewGroup ?: return
        val decor = bottomArea.rootView
        val loc = IntArray(2)
        bottomArea.getLocationInWindow(loc)
        val slack = decor.height - (loc[1] + bottomArea.height)
        if (slack <= 0 || slack > 400) return
        Diag.dumpLine("slackWeight: slack=$slack -> fullscreenArea.weight=1")
        lp.weight = 1f
        fullscreenArea.layoutParams = lp
    }

    /** 取 View 的资源 id 名，用于识别 DecorView 里的 navigationBarBackground */
    private fun idName(v: View): String = kotlin.runCatching {
        if (v.id == View.NO_ID) "-" else v.resources.getResourceEntryName(v.id)
    }.getOrDefault("-")

    /**
     * 修复百度拼音等"把工具栏/候选栏挂在 candidatesView 里"的输入法：
     * MIUI 重排后 fullscreenArea 远高于此输入法实际的 candidatesArea（wrap），
     * 工具栏贴在区域顶部，与键盘之间出现整屏级空洞（实测百度官方版 751px）。
     * fullscreenArea 里 MIUI 自带的 extractArea 是 weight=1.0 的占位（GONE 时不参与布局），
     * 把它改为 INVISIBLE 即可吃掉上方空间，把 candidatesArea 压到区域底部（紧贴键盘），
     * 且窗口/候选高度变化时由 LinearLayout 自动跟随。
     * 注意不能用 padding/拉伸子链方案：fullscreenArea 是 wrap 时会被反向撑高（实测自激累积）。
     * 微信/Gboard 的 candidatesArea 为空或不可见，直接跳过。
     */
    private fun anchorCandidatesAreaToKeyboard(fullscreenArea: ViewGroup) {
        if (fullscreenArea.paddingTop != 0) {
            fullscreenArea.setPadding(
                fullscreenArea.paddingLeft, 0,
                fullscreenArea.paddingRight, fullscreenArea.paddingBottom
            )
        }
        val children = (0 until fullscreenArea.childCount).map { fullscreenArea.getChildAt(it) }
        val candidatesArea = children.filterIsInstance<ViewGroup>()
            .firstOrNull { idName(it) == "candidatesArea" && it.visibility == View.VISIBLE }
            ?: return
        val extractArea = children.firstOrNull { idName(it) == "extractArea" } ?: return
        val gap = fullscreenArea.height - candidatesArea.height
        if (candidatesArea.height <= 0 || gap <= 50) return
        if (extractArea.visibility == View.GONE) {
            Diag.dumpLine("anchor: gap=$gap extractArea GONE->INVISIBLE")
            extractArea.visibility = View.INVISIBLE
        }
    }

    private fun reconcileMiuiBottomFrame(inputFrame: ViewGroup) {
        val frameViews = miuiBottomFrameViews[inputFrame] ?: return
        val fullscreenArea = frameViews.first.get() ?: return
        val rootView = frameViews.second.get() ?: return
        val bottomArea = frameViews.third.get() ?: return
        // 兼容 legacy（targetSdk<35）输入法：先修正被系统收缩的窗口内容区与底栏 margin
        compensateLegacyWindowInsets(rootView, bottomArea)
        anchorCandidatesAreaToKeyboard(fullscreenArea)
        giveFullscreenAreaSlackWeight(fullscreenArea, bottomArea)
        val contentView = (0 until inputFrame.childCount)
            .firstNotNullOfOrNull { index ->
                inputFrame.getChildAt(index).takeIf { it.visibility == View.VISIBLE }
            }
        val navigationInset = rootView.rootWindowInsets
            ?.getInsets(WindowInsets.Type.navigationBars())
            ?.bottom
            ?.takeIf { it > 0 }

        val bottomAreaActive = navigationInset?.let {
            isBottomAreaActive(rootView, inputFrame, bottomArea, it)
        } == true

        Diag.dump("reconcile if=${System.identityHashCode(inputFrame)} " +
            "navInset=$navigationInset bottomActive=$bottomAreaActive " +
            "content=${contentView?.javaClass?.name?.substringAfterLast('.')} " +
            "contentPB=${contentView?.paddingBottom}", rootView.rootView, throttleMs = 600)

        if (!bottomAreaActive) {
            restoreMiuiBottomFrame(inputFrame, fullscreenArea)
            restoreNavigationPadding(inputFrame)
            return
        }
        if (contentView == null) {
            restoreMiuiBottomFrame(inputFrame, fullscreenArea)
            restoreNavigationPadding(inputFrame)
            return
        }
        val adjustedContentReference = adjustedImeContentViews[inputFrame]
        val adjustedContentView = adjustedContentReference?.get()
        if (adjustedContentReference != null && adjustedContentView !== contentView) {
            restoreMiuiBottomFrame(inputFrame, fullscreenArea)
        }

        val originalPadding = originalImeContentBottomPaddings[contentView]
        val isCurrentContentAdjusted = adjustedImeContentViews[inputFrame]?.get() === contentView
        val isAlreadyAdjusted = isCurrentContentAdjusted &&
            originalPadding == navigationInset &&
            contentView.paddingBottom == 0
        val fillsInputFrame = inputFrame.paddingBottom == 0 &&
            contentView.top == inputFrame.paddingTop &&
            contentView.bottom == inputFrame.height
        if (!fillsInputFrame ||
            contentView.paddingBottom != navigationInset && !isAlreadyAdjusted
        ) {
            if (isCurrentContentAdjusted) restoreMiuiBottomFrame(inputFrame, fullscreenArea)
            stripRedundantNavigationPadding(inputFrame, navigationInset)
            return
        }

        restoreNavigationPadding(inputFrame)
        originalImeContentBottomPaddings.putIfAbsent(contentView, contentView.paddingBottom)
        if (!isAlreadyAdjusted) {
            Diag.dumpLine("adjust: ${contentView.javaClass.name.substringAfterLast('.')}.paddingBottom " +
                "${contentView.paddingBottom} -> ${contentView.paddingBottom - navigationInset}")
            contentView.setPadding(
                contentView.paddingLeft,
                contentView.paddingTop,
                contentView.paddingRight,
                contentView.paddingBottom - navigationInset
            )
        }
        adjustedImeContentViews[inputFrame] = WeakReference(contentView)
        if (!expandFullscreenArea(fullscreenArea, navigationInset)) {
            restoreMiuiBottomFrame(inputFrame, fullscreenArea)
        }
    }

    private fun expandFullscreenArea(fullscreenArea: ViewGroup, navigationInset: Int): Boolean {
        val params = fullscreenArea.layoutParams ?: return false
        val previous = originalFullscreenAreaHeights[fullscreenArea]
        val currentHeight = params.height
        val baseHeight = when {
            previous == null -> currentHeight
            currentHeight == previous[2] && navigationInset == previous[1] -> return true
            currentHeight == previous[2] || currentHeight == previous[0] -> previous[0]
            else -> currentHeight
        }
        val targetHeight = if (baseHeight >= 0) {
            baseHeight + navigationInset
        } else {
            fullscreenArea.measuredHeight + navigationInset
        }
        originalFullscreenAreaHeights[fullscreenArea] = intArrayOf(
            baseHeight,
            navigationInset,
            targetHeight
        )
        if (currentHeight != targetHeight) {
            params.height = targetHeight
            fullscreenArea.layoutParams = params
        }
        return true
    }

    private fun restoreMiuiBottomFrame(inputFrame: ViewGroup, fullscreenArea: ViewGroup) {
        adjustedImeContentViews.remove(inputFrame)?.get()?.let { view ->
            val paddingBottom = originalImeContentBottomPaddings.remove(view)
            if (paddingBottom != null && view.paddingBottom == 0) {
                view.setPadding(
                    view.paddingLeft,
                    view.paddingTop,
                    view.paddingRight,
                    paddingBottom
                )
            }
        }
        val height = originalFullscreenAreaHeights.remove(fullscreenArea) ?: return
        val params = fullscreenArea.layoutParams ?: return
        if (params.height == height[2]) {
            params.height = height[0]
            fullscreenArea.layoutParams = params
        }
    }

    /**
     * 豆包输入法 1.5.0 这类输入法：它的输入视图是 wrap_content + gravity=bottom 挂在
     * weight=1 的 inputArea 里，不铺满输入区域，上面那条"内容视图铺满就扣 padding"的路径
     * 进不去；而它自留的导航栏 padding 还在往下几层的容器上（实测 keyboard_whole，padBottom=65）。
     * 全面屏优化下导航栏那块位置已由 MIUI 底栏占据，这层 padding 就是键盘与底栏之间的空洞。
     */
    private fun stripRedundantNavigationPadding(inputFrame: ViewGroup, navigationInset: Int) {
        adjustedNavPaddingViews[inputFrame]?.get()?.let { adjusted ->
            // 已扣过就保持原状：再搜一遍会把原值还原再扣掉，形成布局抖动
            if (adjusted.paddingBottom == 0) return
            adjustedNavPaddingViews.remove(inputFrame)
            restoreNavigationPaddingTo(adjusted)
        }
        val target = findNavigationPaddingOwner(inputFrame, navigationInset, 0) ?: return
        originalNavPaddingBottoms.putIfAbsent(target, target.paddingBottom)
        adjustedNavPaddingViews[inputFrame] = WeakReference(target)
        Diag.dumpLine("navPadding: ${target.javaClass.name.substringAfterLast('.')}" +
            "/${idName(target)} paddingBottom ${target.paddingBottom} -> " +
            "${target.paddingBottom - navigationInset}")
        target.setPadding(
            target.paddingLeft,
            target.paddingTop,
            target.paddingRight,
            target.paddingBottom - navigationInset
        )
    }

    /**
     * 在输入区域的子树里找"底部正好空出导航栏 inset"的那个容器。
     * 要求 padding 是尾部真空（可见子内容确实止于 padding 之上），避免误伤只是恰好
     * 带同样 padding 值的装饰视图。
     */
    private fun findNavigationPaddingOwner(view: View, navigationInset: Int, depth: Int): View? {
        if (depth > NAV_PADDING_MAX_DEPTH || view !is ViewGroup) return null
        for (i in 0 until view.childCount) {
            val child = view.getChildAt(i)
            if (child.visibility != View.VISIBLE || child.paddingBottom != navigationInset) continue
            if (child !is ViewGroup || child.height <= navigationInset) continue
            var contentBottom = 0
            for (j in 0 until child.childCount) {
                val grandChild = child.getChildAt(j)
                if (grandChild.visibility == View.VISIBLE) {
                    contentBottom = maxOf(contentBottom, grandChild.bottom)
                }
            }
            if (contentBottom > child.height - child.paddingBottom + NAV_PADDING_TOLERANCE) continue
            return child
        }
        for (i in 0 until view.childCount) {
            findNavigationPaddingOwner(view.getChildAt(i), navigationInset, depth + 1)?.let { return it }
        }
        return null
    }

    private fun restoreNavigationPadding(inputFrame: ViewGroup) {
        adjustedNavPaddingViews.remove(inputFrame)?.get()?.let { restoreNavigationPaddingTo(it) }
    }

    private fun restoreNavigationPaddingTo(view: View) {
        val paddingBottom = originalNavPaddingBottoms.remove(view) ?: return
        if (view.paddingBottom == 0) {
            view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, paddingBottom)
        }
    }

    private fun isBottomAreaActive(
        rootView: View,
        inputFrame: View,
        bottomArea: View,
        navigationInset: Int
    ): Boolean {
        if (!bottomArea.isShown || bottomArea.height < navigationInset) return false
        val rootLocation = IntArray(2)
        val inputLocation = IntArray(2)
        val bottomLocation = IntArray(2)
        rootView.getLocationOnScreen(rootLocation)
        inputFrame.getLocationOnScreen(inputLocation)
        bottomArea.getLocationOnScreen(bottomLocation)
        return bottomLocation[1] + bottomArea.height == rootLocation[1] + rootView.height &&
            inputLocation[1] + inputFrame.height == bottomLocation[1]
    }

    /**
     * Hook 获取应用列表权限，使当前输入法可见其他输入法。
     * 用于修复部分输入法（搜狗输入法小米版等）缺少获取输入法列表权限，导致切换输入法功能不能显示其他输入法的问题。
     */
    private fun startPermissionHook() {
        runCatching {
            findMethod("com.android.server.inputmethod.InputMethodManagerServiceImpl") {
                name == "isCallingBetweenCustomIME"
            }.hookAfter { param ->
                if (param.result == true) return@hookAfter
                val context = param.args[0] as Context
                val uid = param.args[1] as Int
                val currentInputMethodPackageName = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.DEFAULT_INPUT_METHOD
                )?.substringBefore('/') ?: return@hookAfter
                val packagesForUid = context.packageManager.getPackagesForUid(uid) ?: return@hookAfter
                if (packagesForUid.contains(currentInputMethodPackageName)) {
                    param.result = true
                }
            }
        }.onFailure {
            Log.i("Failed: Hook method isCallingBetweenCustomIME")
            Log.i(it)
        }
    }

    /**
     * Hook InputProvider的输入法白名单，修复当前输入法无法获得剪贴板的问题
     */
    private fun startPackageValidationHook(lpparam: XC_LoadPackage.LoadPackageParam) {
        runCatching {
            System.loadLibrary("dexkit")
            DexKitBridge.create(lpparam.appInfo.sourceDir).use { bridge ->
                bridge.findMethod {
                    matcher {
                        declaredClass = "com.miui.provider.InputProvider"
                        returnType = "boolean"
                        usingStrings(
                            "InputProvider",
                            "Invalid caller UID: ",
                            "No package name for UID: ",
                            "Package validation failed: ",
                            "Unexpected error during package validation"
                        )
                    }
                }.singleOrNull()?.getMethodInstance(lpparam.classLoader)?.hookBefore { param ->
                    val callingUid = Binder.getCallingUid()
                    val context = param.thisObject.invokeMethodAutoAs<Context>("getContext") ?: return@hookBefore
                    val packagesForUid = context.packageManager.getPackagesForUid(callingUid) ?: return@hookBefore
                    val currentInputMethodPackageName = Settings.Secure.getString(
                        context.contentResolver,
                        Settings.Secure.DEFAULT_INPUT_METHOD
                    )?.substringBefore('/') ?: return@hookBefore
                    if (packagesForUid.contains(currentInputMethodPackageName)) {
                        param.result = true
                    }
                }
            }
        }.onFailure {
            Log.i("Failed: Hook package validation")
            Log.i(it)
        }
    }
}

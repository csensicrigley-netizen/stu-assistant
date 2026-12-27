package com.stuassistant.app.nativeapp

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion
import com.stuassistant.app.nativeapp.local.MedCaptcha
import kotlinx.coroutines.*
import org.json.JSONObject

@Composable fun NativeDataImage(data:String,label:String,onClick:(()->Unit)?=null) {
    val decoded by produceState<Pair<Boolean,ImageBitmap?>>(false to null, data) {
        val image = withContext(Dispatchers.Default) {
            runCatching {
                if (data.isBlank() || data.length > 2_800_000) null
                else {
                    val raw = data.substringAfter("base64,", data.substringAfter(',', data))
                    val bytes = Base64.decode(raw, Base64.DEFAULT)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    if (bounds.outWidth !in 1..4096 || bounds.outHeight !in 1..4096 || bounds.outWidth.toLong() * bounds.outHeight > 4_000_000) null
                    else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }
            }.getOrNull()
        }
        value = true to image
    }
    val (loaded, bitmap) = decoded
    Box(
        Modifier
            .heightIn(min = 48.dp)
            .then(
                if (onClick != null) {
                    Modifier
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onClick,
                        )
                        .semantics { contentDescription = label }
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        when {
            bitmap != null -> Image(bitmap, label, modifier = Modifier.heightIn(min = 48.dp, max = 180.dp))
            !loaded -> NText("读取中…", 13, muted = true)
            else -> NText("图像没有读出来，点一下重新读取", 14, muted = true)
        }
    }
}

private fun medError(error:Throwable):String=formatLocalError(error,scope="med")

@Composable fun NativeMedicalScreen(store:NativeStore,s:NativeState,onNavigate:(String)->Unit) {
    val semester=remember { (AcademicCalendar.position()?.term?:AcademicCalendar.currentOrNext(AcademicClock.moment().date)).id }
    val scope=rememberCoroutineScope()
    val context=LocalContext.current
    val reduced=LocalLiquidGlassReducedMotion.current
    var status by remember {
        mutableStateOf<JSONObject?>(
            JSONObject().apply {
                put("linked", s.medLinked)
                if (s.medUsername.isNotBlank()) put("username", s.medUsername)
                if (s.medName.isNotBlank()) put("name", s.medName)
            },
        )
    }
    var mode by remember {mutableStateOf("sso")}
    var username by remember {mutableStateOf("")}
    var password by remember {mutableStateOf("")}
    var code by remember {mutableStateOf("")}
    var captcha by remember {mutableStateOf<MedCaptcha?>(null)}
    var loadingImage by remember {mutableStateOf(false)}
    var captchaRequest by remember {mutableIntStateOf(0)}
    var busy by remember {mutableStateOf<String?>(null)}
    var problem by remember {mutableStateOf<String?>(null)}
    var done by remember {mutableStateOf<String?>(null)}

    suspend fun refreshCaptcha(reportError:Boolean=true,clearProblem:Boolean=false) {
        if(loadingImage)return
        val request=++captchaRequest
        loadingImage=true;captcha=null;code=""
        if(clearProblem) problem=null
        try {
            val result=store.fetchMedCaptchaLocal()
            if(request==captchaRequest) captcha=result
        } catch(e:CancellationException){throw e}
        catch(e:Exception){if(request==captchaRequest&&reportError) problem=medError(e)}
        finally{if(request==captchaRequest) loadingImage=false}
    }

    CampusAutoProbeEffect(store, s)

    LaunchedEffect(store) {
        try {
            status = withContext(Dispatchers.IO) { store.medStatusLocal() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            status = JSONObject().put("linked", false)
        }
    }
    val isLinked = status?.optBoolean("linked") == true
    LaunchedEffect(mode, isLinked) {
        if (!isLinked && mode == "local" && captcha == null && !loadingImage) {
            refreshCaptcha()
        }
    }

    val pageActive = LocalNativePageActive.current
    BackHandler(enabled = pageActive) { onNavigate("me") }
    NPage("医学院教务","本机直连",actions={NButton("‹ 我的",{onNavigate("me")},haptic=NativeButtonHaptic.Navigation)}) {
        Column(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                NText("账号与密码仅用于直连医学院。课表、成绩和考试信息加密保存在本机。", 14, muted = true, modifier = Modifier.weight(1f))
                EntryFusion()
            }
            AnimatedVisibility(
                visible = shouldShowBindPreflightCard(s.campusNetwork, source = "med_jw"),
                enter = campusExpandEnter(reduced),
                exit = campusCollapseExit(reduced),
            ) {
                Box(Modifier.fillMaxWidth().padding(top = 18.dp)) {
                    CampusNetworkPreflightBanner(
                        snapshot = s.campusNetwork,
                        source = "med_jw",
                        onRecheck = { store.checkCampusConnection(force = true) },
                        onCopyDirectRule = { copyDirectProxyRuleToClipboard(context) },
                        onOpenWebVpn = { nativeOpenLink(context, NativeStore.WEBVPN_URL) },
                        footer = {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                NText(
                                    "暂不便直连时，可先离线导入课表",
                                    12,
                                    muted = true,
                                    modifier = Modifier.weight(1f),
                                )
                                NButton(
                                    "手动导入",
                                    { onNavigate("import") },
                                    haptic = NativeButtonHaptic.Navigation,
                                )
                            }
                        },
                    )
                }
            }
        }
        if(isLinked) NCard {
            NText("已连接医学院教务",18,true)
            NText(listOf(status?.optString("name").orEmpty(),status?.optString("username").orEmpty()).filter{it.isNotBlank()}.joinToString(" · "),14,muted=true)
            NText("本机 Android Keystore 仅加密保留医学院会话凭证，未保存密码。凭证过期时会提示你重新连一次。",14,muted=true)
            FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                NButton(
                    if(busy=="sync")"正在同步…"else"立即同步",
                    {
                        if(busy!=null)return@NButton
                        busy="sync";problem=null;done=null
                        scope.launch {
                            try {
                                val res=store.syncMedLocal(semester)
                                done="已本机同步 ${res.optString("semester", semester)}：${res.optInt("courses")} 门课、${res.optInt("meetings")} 个上课时间。"
                            } catch(e:CancellationException){throw e}
                            catch(e:Exception){problem=medError(e)}
                            finally{busy=null}
                        }
                    },
                    busy==null,
                    true,
                    haptic=NativeButtonHaptic.Submit,
                )
                NButton(
                    if(busy=="unlink")"正在解除…"else"解除绑定",
                    {
                        if(busy!=null)return@NButton
                        busy="unlink";problem=null;done=null
                        scope.launch {
                            try {
                                store.unlinkMedLocal()
                                status=JSONObject().put("linked",false)
                                done="已经解除绑定，本机保存的医学院登录凭证已删除。"
                                if(mode=="local") refreshCaptcha(reportError=false)
                            } catch(e:CancellationException){throw e}
                            catch(e:Exception){problem=medError(e)}
                            finally{busy=null}
                        }
                    },
                    busy==null,
                    haptic=NativeButtonHaptic.Destructive,
                )
            }
        } else NCard {
            NChips(
                listOf("sso" to "统一认证", "local" to "教务口令"),
                mode,
                onSelect = { selected ->
                    if (busy == null && selected != mode) {
                        mode = selected
                        problem = null
                        done = null
                    }
                },
                haptic = "selection",
            )
            NText(
                if (mode == "sso") "使用学校统一认证密码，无需图形验证码。"
                else "使用医学院教务本地口令和图形验证码。",
                14, muted = true,
            )
            NField("学号 / 账号",username,{username=it},enabled=busy==null)
            NField("密码",password,{password=it},password=true,placeholder=if(mode=="sso")"学校统一认证密码"else"医学院教务本地密码",enabled=busy==null)
            NText("本机只保留加密的会话凭证，密码用后即清。",13,muted=true)
            if(mode=="local") {
                NField("图形验证码",code,{code=it},placeholder="输入下图中的字符",enabled=busy==null)
                Row(Modifier.fillMaxWidth(), verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.widthIn(max=140.dp)) {
                        if(captcha!=null&&!loadingImage) NativeDataImage(
                            captcha!!.imageDataUrl,
                            "图形验证码，点一下换一张",
                            onClick = if (busy == null) ({ scope.launch { refreshCaptcha(reportError = true, clearProblem = true) } }) else null,
                        )
                        else NButton(
                            if(loadingImage)"读取中…"else"获取验证码",
                            {scope.launch {refreshCaptcha(reportError=true,clearProblem=true)}},
                            !loadingImage&&busy==null,
                            haptic=NativeButtonHaptic.Utility,
                        )
                    }
                    NText("点图片换一张",13,muted=true,modifier=Modifier.weight(1f))
                }
            }
            NButton(
                if(busy=="login")"正在本机直连…"else"连接并同步",
                {
                    if(busy!=null)return@NButton
                    when {
                        mode=="local"&&(captcha==null||loadingImage)->{problem="验证码还没取到，点一下图片换一张。"}
                        username.trim().isEmpty()||password.isEmpty()->{problem="账号和密码都要填。"}
                        mode=="local"&&code.trim().length<3->{problem="验证码看着不像对的，照着图片再敲一遍。"}
                        else->{
                            val submittedMode=mode
                            val submittedUser=username.trim()
                            val submittedPass=password
                            val submittedCode=if(submittedMode=="local")code.trim()else""
                            val submittedYzm=if(submittedMode=="local")captcha?.yzmCode.orEmpty()else""
                            busy="login";problem=null;done=null
                            scope.launch {
                                try {
                                    val res=store.bindMedLocal(
                                        mode=submittedMode,
                                        username=submittedUser,
                                        password=submittedPass,
                                        verifyCode=submittedCode,
                                        yzmCode=submittedYzm,
                                        semester=semester,
                                    )
                                    password=""
                                    status=JSONObject()
                                        .put("linked",true)
                                        .put("username",res.optString("username",submittedUser))
                                        .put("name",res.optString("name"))
                                    val summary=res.optJSONObject("summary")
                                    done="已本机同步 ${summary?.optString("semester",semester) ?: semester}：${summary?.optInt("courses") ?: 0} 门课、${summary?.optInt("meetings") ?: 0} 个上课时间。"
                                } catch(e:CancellationException){throw e}
                                catch(e:Exception){
                                    problem=medError(e)
                                    if(submittedMode=="local") refreshCaptcha(reportError=false)
                                } finally{busy=null}
                            }
                        }
                    }
                },
                busy==null,
                true,
                Modifier.fillMaxWidth(),
                haptic=NativeButtonHaptic.Submit,
            )
        }
        NError(problem)
        if(done!=null) NText("✓ $done",14)
        if (!isLinked && busy == null) EntryRoute("离线导入课表", "calendar") { onNavigate("import") }
        NText("医学院教务与本部系统独立。连接地址为 jwgl.med.stu.edu.cn 和 sso.med.stu.edu.cn。",13,muted=true)
    }
}

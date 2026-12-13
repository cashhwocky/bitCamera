package com.bitdroid.camera

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.*
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.camera.core.*
import androidx.camera.video.*
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
 private val blue = 0xff80b0ff.toInt()
 private val prefs by lazy { getSharedPreferences("camera",0) }
 private val worker = Executors.newSingleThreadExecutor()
 private val handler = Handler(Looper.getMainLooper())
 private lateinit var root: LinearLayout
 private lateinit var preview: PreviewView
 private lateinit var finder: FrameLayout
 private lateinit var status: TextView
 private var provider: ProcessCameraProvider? = null
 private var camera: Camera? = null
 private var capture: ImageCapture? = null
 private var front = false
 private var last: Uri? = null
 private var busy = false
 private var mode = "Photo"
 private var video: VideoCapture<Recorder>? = null
 private var recording: Recording? = null
 private lateinit var shutter: View
 private var exposure = 0f
 private fun dp(n:Int) = (n*resources.displayMetrics.density).toInt()
 private fun bg(c:Int,r:Int=20) = GradientDrawable().apply { setColor(c); cornerRadius=dp(r).toFloat() }
 private fun label(s:String,size:Float=15f) = TextView(this).apply { text=s; textSize=size; setTextColor(Color.WHITE); gravity=Gravity.CENTER_VERTICAL }
 private fun button(s:String, action:()->Unit) = Button(this).apply { text=s; isAllCaps=false; setTextColor(Color.WHITE); textSize=13f; background=bg(0xff191c22.toInt(),24); setOnClickListener { action() } }
 private fun iconButton(kind:String, action:()->Unit)=object:View(this){ val p=Paint(3).apply { color=Color.WHITE; strokeWidth=2f; style=Paint.Style.STROKE; strokeCap=Paint.Cap.ROUND }; init { contentDescription=kind; setOnClickListener { action() } }; override fun onDraw(c:Canvas){ c.save(); c.translate(width/2f,height/2f); c.scale(dp(24)/24f,dp(24)/24f); when(kind){ "Flash"->{ val a=android.graphics.Path(); a.moveTo(2f,-10f);a.lineTo(-7f,2f);a.lineTo(0f,2f);a.lineTo(-2f,10f);a.lineTo(8f,-3f);a.lineTo(1f,-3f);a.close();c.drawPath(a,p) }; "Timer"->{c.drawCircle(0f,1f,9f,p);c.drawLine(0f,1f,0f,-5f,p);c.drawLine(0f,1f,4f,3f,p)}; "Settings"->{for(i in -1..1){c.drawLine(-10f,i*7f,10f,i*7f,p);c.drawCircle(if(i==0)4f else -4f,i*7f,2f,p)}}; "Switch"->{c.drawArc(RectF(-9f,-9f,9f,9f),200f,145f,false,p);c.drawArc(RectF(-9f,-9f,9f,9f),20f,145f,false,p);c.drawLine(9f,-3f,9f,-9f,p);c.drawLine(9f,-3f,3f,-3f,p);c.drawLine(-9f,3f,-9f,9f,p);c.drawLine(-9f,3f,-3f,3f,p)}; else->{c.drawRoundRect(RectF(-10f,-8f,10f,8f),3f,3f,p);c.drawCircle(0f,0f,4f,p)} };c.restore() } }
 private fun row() = LinearLayout(this).apply { gravity=Gravity.CENTER; orientation=LinearLayout.HORIZONTAL }
 private fun add(r:LinearLayout,v:View) { r.addView(v,LinearLayout.LayoutParams(0,dp(48),1f).apply { setMargins(dp(3),dp(3),dp(3),dp(3)) }) }
 private fun toast(s:String) = Toast.makeText(this,s,Toast.LENGTH_SHORT).show()
 override fun onCreate(b:Bundle?) { super.onCreate(b); window.attributes=window.attributes.apply { screenBrightness=if(prefs.getBoolean("bright",true)) 1f else -1f }; window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); window.statusBarColor=Color.BLACK; window.navigationBarColor=Color.BLACK; screen(); if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(Manifest.permission.CAMERA),1) else start() }
 override fun onRequestPermissionsResult(r:Int,p:Array<String>,g:IntArray) { super.onRequestPermissionsResult(r,p,g); if(r==2){if(g.firstOrNull()==PackageManager.PERMISSION_GRANTED)record();return}; if(g.firstOrNull()==PackageManager.PERMISSION_GRANTED) start() else toast("Camera permission is required") }
 private fun screen() {
 root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK); setPadding(0,dp(4),0,dp(6)) }; setContentView(root)
 val top=row(); root.addView(top,LinearLayout.LayoutParams(-1,dp(68))); top.setPadding(dp(54),0,dp(54),0); add(top,iconButton("Flash"){ val n=(prefs.getInt("flash",0)+1)%3; prefs.edit().putInt("flash",n).apply(); flash(); toast(listOf("Flash off","Flash auto","Flash on")[n]) }); add(top,iconButton("Timer"){ choose("Timer","timer",arrayOf("Off","2 seconds","5 seconds","10 seconds")) }); add(top,TextView(this).apply { text=if(prefs.getInt("ratio",0)==0)"4:3" else "16:9"; gravity=Gravity.CENTER; setTextColor(Color.WHITE); setOnClickListener { if(recording==null&&!busy)choose("Aspect ratio","ratio",arrayOf("4:3","16:9")) } }); add(top,iconButton("Settings"){ if(!busy && recording==null)settings() })
 finder=FrameLayout(this).apply { background=bg(0xff111111.toInt(),14); clipToOutline=true }; root.addView(finder,LinearLayout.LayoutParams(-1,0,1f))
 preview=PreviewView(this).apply { implementationMode=if(prefs.getBoolean("compat",true)) PreviewView.ImplementationMode.COMPATIBLE else PreviewView.ImplementationMode.PERFORMANCE; scaleType=PreviewView.ScaleType.FILL_CENTER }; finder.addView(preview,FrameLayout.LayoutParams(-1,-1))
 status=label("Starting camera",12f).apply { setPadding(dp(12),dp(6),dp(12),dp(6)); background=bg(0xaa000000.toInt()) }; finder.addView(status,FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.START).apply { setMargins(dp(12),dp(12),0,0) })
 if(prefs.getBoolean("grid",false)) finder.addView(object:View(this){ override fun onDraw(c:android.graphics.Canvas){ val p=android.graphics.Paint().apply { color=0x66ffffff; strokeWidth=1f }; for(i in 1..2){ c.drawLine(width*i/3f,0f,width*i/3f,height.toFloat(),p); c.drawLine(0f,height*i/3f,width.toFloat(),height*i/3f,p) } } },FrameLayout.LayoutParams(-1,-1))
 preview.setOnTouchListener { _,e -> if(e.action==MotionEvent.ACTION_UP){ camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(preview.meteringPointFactory.createPoint(e.x,e.y)).build()); true } else true }
 val zoom=row().apply { background=bg(0xaa000000.toInt(),28) }; finder.addView(zoom,FrameLayout.LayoutParams(dp(210),dp(48),Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin=dp(16) }); for(z in listOf(.5f,1f,2f,5f)) add(zoom,TextView(this).apply { text=if(z==.5f) "0.5" else z.toInt().toString()+"x"; gravity=Gravity.CENTER; textSize=13f; setTextColor(if(z==1f)blue else Color.WHITE); setOnClickListener { val state=camera?.cameraInfo?.zoomState?.value; if(state!=null){camera?.cameraControl?.setZoomRatio(z.coerceIn(state.minZoomRatio,state.maxZoomRatio)); for(i in 0 until zoom.childCount)(zoom.getChildAt(i) as TextView).setTextColor(Color.WHITE); setTextColor(blue)} } })
 val exposureButton=TextView(this).apply { text="☼"; contentDescription="Exposure compensation"; textSize=24f; gravity=Gravity.CENTER; setTextColor(Color.WHITE); background=bg(0x99000000.toInt(),24); setOnClickListener { val slider=SeekBar(this@MainActivity).apply { max=12; progress=(exposure*2+6).toInt().coerceIn(0,12); progressTintList=ColorStateList.valueOf(blue); thumbTintList=ColorStateList.valueOf(blue); setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{override fun onStartTrackingTouch(s:SeekBar){};override fun onStopTrackingTouch(s:SeekBar){};override fun onProgressChanged(s:SeekBar,n:Int,user:Boolean){if(user){exposure=(n-6)/2f;applyExposure()}}}) }; android.app.AlertDialog.Builder(this@MainActivity).setTitle("Exposure").setView(slider).setPositiveButton("Done",null).show() } }; finder.addView(exposureButton,FrameLayout.LayoutParams(dp(44),dp(44),Gravity.BOTTOM or Gravity.END).apply {rightMargin=dp(12);bottomMargin=dp(72)})
 val modes=row(); modes.setPadding(dp(64),0,dp(64),0); for(m in listOf("Photo","Video","Detail")) add(modes,TextView(this).apply { text=m; gravity=Gravity.CENTER; textSize=15f; setTextColor(if(m==mode)blue else 0xffaaaaaa.toInt()); if(m==mode){background=bg(0xff192b43.toInt(),24);setTypeface(null,android.graphics.Typeface.BOLD)}; setOnClickListener { if(!busy && recording==null && mode!=m){mode=m; screen(); bind()} } })
 val bottom=row().apply { background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,intArrayOf(Color.BLACK,0xff081426.toInt())); setPadding(0,dp(8),0,dp(8)) }; root.addView(bottom,LinearLayout.LayoutParams(-1,dp(100))); add(bottom,iconButton("Gallery"){ last?.let { runCatching { startActivity(Intent(Intent.ACTION_VIEW,it).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }.onFailure { toast("No gallery available") } } ?: toast("No photo captured yet") })
 shutter=object:View(this){override fun onDraw(c:Canvas){super.onDraw(c); val p=Paint(3).apply{color=if(mode=="Video")0xffff383e.toInt() else Color.WHITE}; if(recording!=null)c.drawRoundRect(RectF(width*.32f,height*.32f,width*.68f,height*.68f),dp(5).toFloat(),dp(5).toFloat(),p) else c.drawCircle(width/2f,height/2f,width/2f-dp(6),p)}}.apply { background=GradientDrawable().apply { shape=GradientDrawable.OVAL; setColor(Color.BLACK); setStroke(dp(2),Color.WHITE) }; contentDescription="Take photo"; setOnClickListener { if(mode=="Video") record() else take() } }; bottom.addView(shutter,LinearLayout.LayoutParams(dp(76),dp(76)).apply { setMargins(dp(12),0,dp(12),0) }); add(bottom,iconButton("Switch"){ if(!busy && recording==null){front=!front; bind()} }); root.addView(modes,LinearLayout.LayoutParams(-1,dp(60)));
 }
 private fun start(){ val f=ProcessCameraProvider.getInstance(this); f.addListener({ runCatching { provider=f.get(); bind() }.onFailure { status.text="Camera unavailable" } },ContextCompat.getMainExecutor(this)) }
 private fun bind(){ val p=provider?:return; try { p.unbindAll(); capture=null; video=null; val pr=Preview.Builder().build(); pr.setSurfaceProvider(preview.surfaceProvider); if(mode=="Video"){ val selector=if(front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA; val recorder=Recorder.Builder().setQualitySelector(QualitySelector.fromOrderedList(when(prefs.getInt("quality",0)){1->listOf(Quality.HD,Quality.SD);2->listOf(Quality.SD);else->listOf(Quality.FHD,Quality.HD,Quality.SD)})).build(); val v=VideoCapture.withOutput(recorder); video=v; camera=p.bindToLifecycle(this,selector,pr,v); applyExposure(); status.text=""; return }; val ratio=if(prefs.getInt("ratio",0)==0) AspectRatio.RATIO_4_3 else AspectRatio.RATIO_16_9; capture=ImageCapture.Builder().setTargetAspectRatio(ratio).setCaptureMode(if(mode=="Motion"||prefs.getBoolean("speed",false)) ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY else ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).setJpegQuality(if(mode=="Detail") 100 else 95).build(); val selector=if(front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA; camera=p.bindToLifecycle(this,selector,pr,capture); flash(); applyExposure(); status.text="" } catch(e:Exception){ status.text="Camera unavailable"; toast(e.message?.take(120)?:"Camera error") } }
 private fun applyExposure(){ val c=camera?:return; val e=c.cameraInfo.exposureState; if(e.isExposureCompensationSupported){ val step=e.exposureCompensationStep.toFloat(); if(step>0) c.cameraControl.setExposureCompensationIndex(kotlin.math.round(exposure/step).toInt().coerceIn(e.exposureCompensationRange.lower,e.exposureCompensationRange.upper)) } }
 private fun record(){ recording?.let { it.stop(); return }; val v=video?:return; if(prefs.getBoolean("audio",true)&&checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO),2);return}; try { val values=ContentValues().apply {put(MediaStore.Video.Media.DISPLAY_NAME,"bitCamera_"+System.currentTimeMillis()+".mp4");put(MediaStore.Video.Media.MIME_TYPE,"video/mp4");put(MediaStore.Video.Media.RELATIVE_PATH,"DCIM/bitCamera")}; val out=MediaStoreOutputOptions.Builder(contentResolver,MediaStore.Video.Media.EXTERNAL_CONTENT_URI).setContentValues(values).build(); val pending=v.output.prepareRecording(this,out); recording=(if(prefs.getBoolean("audio",true))pending.withAudioEnabled() else pending).start(ContextCompat.getMainExecutor(this)){ event -> when(event){ is VideoRecordEvent.Start -> {status.text="Recording";shutter.invalidate()}; is VideoRecordEvent.Status -> status.text=String.format(java.util.Locale.US,"%02d:%02d",event.recordingStats.recordedDurationNanos/60000000000L,event.recordingStats.recordedDurationNanos/1000000000L%60); is VideoRecordEvent.Finalize -> {recording=null;shutter.invalidate();status.text="Video"; if(!event.hasError()){last=event.outputResults.outputUri;toast("Video saved")}else toast("Recording failed: "+event.error)}; else -> {} } } }catch(e:Exception){toast(e.message?:"Recording unavailable")} }
 private fun flash(){ capture?.flashMode=when(prefs.getInt("flash",0)){1->ImageCapture.FLASH_MODE_AUTO;2->ImageCapture.FLASH_MODE_ON;else->ImageCapture.FLASH_MODE_OFF} }
 private fun take(){ if(busy)return; val c=capture?:return; busy=true; val delay=listOf(0,2,5,10)[prefs.getInt("timer",0)]; if(delay>0) status.text="Capturing in $delay seconds"; handler.postDelayed({ val values=ContentValues().apply { put(MediaStore.Images.Media.DISPLAY_NAME,"bitCamera_"+System.currentTimeMillis()+".jpg"); put(MediaStore.Images.Media.MIME_TYPE,"image/jpeg"); put(MediaStore.Images.Media.RELATIVE_PATH,"DCIM/bitCamera") }; val out=ImageCapture.OutputFileOptions.Builder(contentResolver,MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values).build(); c.takePicture(out,ContextCompat.getMainExecutor(this),object:ImageCapture.OnImageSavedCallback{ override fun onImageSaved(r:ImageCapture.OutputFileResults){ busy=false; last=r.savedUri; status.text=mode; if(prefs.getBoolean("haptics",true)) root.performHapticFeedback(HapticFeedbackConstants.CONFIRM); toast("Photo saved") }; override fun onError(e:ImageCaptureException){ busy=false; status.text=mode; toast("Capture failed: "+e.message) } }) },delay*1000L) }
 private fun choose(title:String,key:String,items:Array<String>){ android.app.AlertDialog.Builder(this).setTitle(title).setSingleChoiceItems(items,prefs.getInt(key,0)){ d,i->prefs.edit().putInt(key,i).apply(); d.dismiss(); if(key=="ratio")bind() }.setNegativeButton("Cancel",null).show() }
 private fun settings(){
 val dialog=android.app.Dialog(this,android.R.style.Theme_Material_NoActionBar)
 val page=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setBackgroundColor(Color.BLACK)}
 val bar=row().apply {gravity=Gravity.START or Gravity.CENTER_VERTICAL;setPadding(dp(12),0,dp(16),0)}
 val back=label("‹",34f).apply {gravity=Gravity.CENTER;contentDescription="Back";setOnClickListener{dialog.dismiss()}}
 bar.addView(back,LinearLayout.LayoutParams(dp(48),dp(56)));bar.addView(label("Settings",20f));page.addView(bar)
 val scroll=ScrollView(this).apply {isFillViewport=true;clipToPadding=false}
 val list=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setPadding(dp(16),0,dp(16),dp(28))}
 scroll.addView(list);page.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
 list.addView(label("Camera settings",32f).apply {setPadding(dp(8),dp(32),0,dp(32))})
 var group=LinearLayout(this)
 fun section(name:String){list.addView(label(name,13f).apply {setTextColor(blue);setPadding(dp(12),dp(20),0,dp(9))});group=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;background=bg(0xff16181d.toInt(),22);clipToOutline=true};list.addView(group)}
 fun line(){if(group.childCount>0)group.addView(View(this).apply {setBackgroundColor(0xff303238.toInt())},LinearLayout.LayoutParams(-1,dp(1)).apply {leftMargin=dp(16);rightMargin=dp(16)})}
 fun item(name:String,summary:String):LinearLayout{line();val r=row().apply {gravity=Gravity.CENTER_VERTICAL;setPadding(dp(18),dp(14),dp(16),dp(14));minimumHeight=dp(68)};val words=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL};words.addView(label(name,16f));words.addView(label(summary,13f).apply {setTextColor(0xffa1a5ae.toInt());setPadding(0,dp(4),0,0)});r.addView(words,LinearLayout.LayoutParams(0,-2,1f));group.addView(r);return r}
 fun choice(name:String,key:String,options:Array<String>){val r=item(name,options[prefs.getInt(key,0).coerceIn(options.indices)]);val words=r.getChildAt(0) as LinearLayout;val summary=words.getChildAt(1) as TextView;r.addView(label("›",24f).apply {setTextColor(0xff858a94.toInt())});r.setOnClickListener {android.app.AlertDialog.Builder(this).setTitle(name).setSingleChoiceItems(options,prefs.getInt(key,0)){d,i->prefs.edit().putInt(key,i).apply();summary.text=options[i];d.dismiss()}.setNegativeButton("Cancel",null).show()}}
 fun toggle(name:String,summary:String,key:String,def:Boolean){val r=item(name,summary);val sw=Switch(this).apply {isChecked=prefs.getBoolean(key,def);contentDescription=name;thumbTintList=ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked),intArrayOf()),intArrayOf(Color.WHITE,0xffa0a0a0.toInt()));trackTintList=ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked),intArrayOf()),intArrayOf(0xff3978db.toInt(),0xff555961.toInt()));setOnCheckedChangeListener{_,v->prefs.edit().putBoolean(key,v).apply()}};r.addView(sw);r.setOnClickListener{sw.isChecked=!sw.isChecked}}
 section("Photos");choice("Aspect ratio","ratio",arrayOf("4:3","16:9"));choice("Timer","timer",arrayOf("Off","2 seconds","5 seconds","10 seconds"));toggle("Prioritize capture speed","Reduce the delay between photos","speed",false)
 section("Videos");choice("Video quality","quality",arrayOf("1080p","720p","480p"));toggle("Record sound","Use the microphone when recording","audio",true)
 section("Viewfinder");toggle("Grid lines","Show a rule of thirds grid","grid",false);toggle("Compatibility preview","Use an alternative preview surface","compat",true);toggle("Keep display bright","Prevent screen dimming in the camera","bright",true)
 section("Camera controls");toggle("Shutter haptics","Vibrate when a photo is saved","haptics",true);toggle("Volume keys","Use volume buttons to capture","volume",true)
 section("About");item("bitCamera","Native camera for Android")
 dialog.setContentView(page);dialog.setOnDismissListener {window.attributes=window.attributes.apply {screenBrightness=if(prefs.getBoolean("bright",true))1f else -1f};screen();bind()};dialog.show()
 }
 override fun onKeyDown(k:Int,e:KeyEvent):Boolean { if(prefs.getBoolean("volume",true)&&(k==KeyEvent.KEYCODE_VOLUME_UP||k==KeyEvent.KEYCODE_VOLUME_DOWN)){if(e.repeatCount==0){if(mode=="Video")record() else take()};return true};return super.onKeyDown(k,e) }
 override fun onDestroy(){ recording?.stop(); handler.removeCallbacksAndMessages(null); provider?.unbindAll(); worker.shutdown(); super.onDestroy() }
}

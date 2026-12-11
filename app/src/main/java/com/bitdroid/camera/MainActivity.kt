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
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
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
 @Volatile private var stats = "No frame measurements available"
 private fun dp(n:Int) = (n*resources.displayMetrics.density).toInt()
 private fun bg(c:Int,r:Int=20) = GradientDrawable().apply { setColor(c); cornerRadius=dp(r).toFloat() }
 private fun label(s:String,size:Float=15f) = TextView(this).apply { text=s; textSize=size; setTextColor(Color.WHITE); gravity=Gravity.CENTER_VERTICAL }
 private fun button(s:String, action:()->Unit) = Button(this).apply { text=s; isAllCaps=false; setTextColor(Color.WHITE); textSize=13f; background=bg(0xff191c22.toInt(),24); setOnClickListener { action() } }
 private fun row() = LinearLayout(this).apply { gravity=Gravity.CENTER; orientation=LinearLayout.HORIZONTAL }
 private fun add(r:LinearLayout,v:View) { r.addView(v,LinearLayout.LayoutParams(0,dp(48),1f).apply { setMargins(dp(3),dp(3),dp(3),dp(3)) }) }
 private fun toast(s:String) = Toast.makeText(this,s,Toast.LENGTH_SHORT).show()
 override fun onCreate(b:Bundle?) { super.onCreate(b); window.statusBarColor=Color.BLACK; window.navigationBarColor=Color.BLACK; screen(); if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(Manifest.permission.CAMERA),1) else start() }
 override fun onRequestPermissionsResult(r:Int,p:Array<String>,g:IntArray) { super.onRequestPermissionsResult(r,p,g); if(g.firstOrNull()==PackageManager.PERMISSION_GRANTED) start() else toast("Camera permission is required") }
 private fun screen() {
 root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK); setPadding(dp(10),dp(4),dp(10),dp(6)) }; setContentView(root)
 val top=row(); root.addView(top); add(top,button("Flash"){ val n=(prefs.getInt("flash",0)+1)%3; prefs.edit().putInt("flash",n).apply(); flash(); toast(listOf("Flash off","Flash auto","Flash on")[n]) }); add(top,button("Timer"){ choose("Timer","timer",arrayOf("Off","2 seconds","5 seconds","10 seconds")) }); add(top,button("Gemma"){ intelligence() }); add(top,button("Settings"){ settings() })
 finder=FrameLayout(this); root.addView(finder,LinearLayout.LayoutParams(-1,0,1f))
 preview=PreviewView(this).apply { implementationMode=if(prefs.getBoolean("compat",true)) PreviewView.ImplementationMode.COMPATIBLE else PreviewView.ImplementationMode.PERFORMANCE; scaleType=PreviewView.ScaleType.FIT_CENTER }; finder.addView(preview,FrameLayout.LayoutParams(-1,-1))
 status=label("Starting camera",12f).apply { setPadding(dp(12),dp(6),dp(12),dp(6)); background=bg(0xaa000000.toInt()) }; finder.addView(status,FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.START).apply { setMargins(dp(12),dp(12),0,0) })
 if(prefs.getBoolean("grid",false)) finder.addView(object:View(this){ override fun onDraw(c:android.graphics.Canvas){ val p=android.graphics.Paint().apply { color=0x66ffffff; strokeWidth=1f }; for(i in 1..2){ c.drawLine(width*i/3f,0f,width*i/3f,height.toFloat(),p); c.drawLine(0f,height*i/3f,width.toFloat(),height*i/3f,p) } } },FrameLayout.LayoutParams(-1,-1))
 preview.setOnTouchListener { _,e -> if(e.action==MotionEvent.ACTION_UP){ camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(preview.meteringPointFactory.createPoint(e.x,e.y)).build()); true } else true }
 val zoom=row(); root.addView(zoom); for(z in listOf(1f,2f,3f,5f)) add(zoom,button("${z.toInt()}x"){ val state=camera?.cameraInfo?.zoomState?.value; if(state!=null) camera?.cameraControl?.setZoomRatio(z.coerceIn(state.minZoomRatio,state.maxZoomRatio)) })
 val modes=row(); root.addView(modes); for(m in listOf("Photo","Detail","Motion")) add(modes,button(m){ mode=m; status.text=m; bind() })
 val bottom=row().apply { background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,intArrayOf(Color.BLACK,0xff10264c.toInt())); setPadding(0,dp(8),0,dp(8)) }; root.addView(bottom); add(bottom,button("Gallery"){ last?.let { runCatching { startActivity(Intent(Intent.ACTION_VIEW,it).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }.onFailure { toast("No gallery available") } } ?: toast("No photo captured yet") })
 val shutter=View(this).apply { background=GradientDrawable().apply { shape=GradientDrawable.OVAL; setColor(Color.WHITE); setStroke(dp(5),blue) }; contentDescription="Take photo"; setOnClickListener { take() } }; bottom.addView(shutter,LinearLayout.LayoutParams(dp(76),dp(76)).apply { setMargins(dp(12),0,dp(12),0) }); add(bottom,button("Switch"){ front=!front; bind() })
 }
 private fun start(){ val f=ProcessCameraProvider.getInstance(this); f.addListener({ runCatching { provider=f.get(); bind() }.onFailure { status.text="Camera unavailable" } },ContextCompat.getMainExecutor(this)) }
 private fun bind(){ val p=provider?:return; try { p.unbindAll(); val pr=Preview.Builder().build(); pr.setSurfaceProvider(preview.surfaceProvider); val ratio=if(prefs.getInt("ratio",0)==0) AspectRatio.RATIO_4_3 else AspectRatio.RATIO_16_9; capture=ImageCapture.Builder().setTargetAspectRatio(ratio).setCaptureMode(if(mode=="Motion"||prefs.getBoolean("speed",false)) ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY else ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).setJpegQuality(if(mode=="Detail") 100 else 95).build(); val analysis=ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build(); analysis.setAnalyzer(worker){ image -> try { val b=image.planes[0].buffer; var sum=0L; var dark=0; var bright=0; var count=0; var i=0; while(i<b.limit()){ val x=b.get(i).toInt() and 255; sum+=x; if(x<32)dark++; if(x>225)bright++; count++; i+=32 }; if(count>0) stats="Mean luminance ${sum/count}/255, dark samples ${dark*100/count} percent, bright samples ${bright*100/count} percent" } finally { image.close() } }; val selector=if(front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA; camera=try { p.bindToLifecycle(this,selector,pr,capture,analysis) } catch(e:Exception){ p.unbindAll(); stats="Frame analysis unavailable"; p.bindToLifecycle(this,selector,pr,capture) }; flash(); status.text=mode } catch(e:Exception){ status.text="Camera unavailable"; toast(e.message?.take(120)?:"Camera error") } }
 private fun flash(){ capture?.flashMode=when(prefs.getInt("flash",0)){1->ImageCapture.FLASH_MODE_AUTO;2->ImageCapture.FLASH_MODE_ON;else->ImageCapture.FLASH_MODE_OFF} }
 private fun take(){ if(busy)return; val c=capture?:return; busy=true; val delay=listOf(0,2,5,10)[prefs.getInt("timer",0)]; if(delay>0) status.text="Capturing in $delay seconds"; handler.postDelayed({ val values=ContentValues().apply { put(MediaStore.Images.Media.DISPLAY_NAME,"bitCamera_"+System.currentTimeMillis()+".jpg"); put(MediaStore.Images.Media.MIME_TYPE,"image/jpeg"); put(MediaStore.Images.Media.RELATIVE_PATH,"DCIM/bitCamera") }; val out=ImageCapture.OutputFileOptions.Builder(contentResolver,MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values).build(); c.takePicture(out,ContextCompat.getMainExecutor(this),object:ImageCapture.OnImageSavedCallback{ override fun onImageSaved(r:ImageCapture.OutputFileResults){ busy=false; last=r.savedUri; status.text=mode; if(prefs.getBoolean("haptics",true)) root.performHapticFeedback(HapticFeedbackConstants.CONFIRM); toast("Photo saved") }; override fun onError(e:ImageCaptureException){ busy=false; status.text=mode; toast("Capture failed: "+e.message) } }) },delay*1000L) }
 private fun choose(title:String,key:String,items:Array<String>){ android.app.AlertDialog.Builder(this).setTitle(title).setSingleChoiceItems(items,prefs.getInt(key,0)){ d,i->prefs.edit().putInt(key,i).apply(); d.dismiss(); if(key=="ratio")bind() }.setNegativeButton("Cancel",null).show() }
 private fun settings(){ val scroll=ScrollView(this).apply { setBackgroundColor(Color.BLACK) }; val list=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(20),dp(20),dp(20),dp(20)) }; scroll.addView(list); val dialog=android.app.Dialog(this,android.R.style.Theme_Material_NoActionBar); dialog.setContentView(scroll); list.addView(button("Back"){dialog.dismiss()}); list.addView(label("Camera settings",32f).apply { setPadding(0,dp(40),0,dp(24)) }); fun section(s:String){list.addView(label(s,14f).apply { setTextColor(blue); setPadding(0,dp(24),0,dp(8)) })}; fun toggle(s:String,k:String,def:Boolean){list.addView(Switch(this).apply { text=s; setTextColor(Color.WHITE); isChecked=prefs.getBoolean(k,def); thumbTintList=ColorStateList.valueOf(blue); setPadding(dp(12),dp(14),dp(12),dp(14)); background=bg(0xff17191e.toInt()); setOnCheckedChangeListener { _,v->prefs.edit().putBoolean(k,v).apply() } })}; section("Intelligent photography"); list.addView(button("Gemma model and scene advice"){intelligence()}); section("Capture"); list.addView(button("Aspect ratio"){choose("Aspect ratio","ratio",arrayOf("4:3","16:9"))}); list.addView(button("Timer"){choose("Timer","timer",arrayOf("Off","2 seconds","5 seconds","10 seconds"))}); toggle("Prioritize capture speed","speed",false); toggle("Shutter haptics","haptics",true); toggle("Volume keys capture photos","volume",true); section("Viewfinder"); toggle("Grid lines","grid",false); toggle("Compatibility preview","compat",true); section("About"); list.addView(label("bitCamera 0.1 · Camera2",14f)); dialog.setOnDismissListener { screen(); bind() }; dialog.show() }
 private fun intelligence(){ if(!LocalBrain.accepted(this)){ android.app.AlertDialog.Builder(this).setTitle("Gemma model").setMessage("Download the same local model as Vee (about 555 MB). Review the model terms and use policy before accepting. Only measured scene statistics are sent to the local model.").setNeutralButton("Terms"){_,_->startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(LocalBrain.TERMS)))}.setNegativeButton("Use policy"){_,_->startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(LocalBrain.POLICY)))}.setPositiveButton("Accept"){_,_->LocalBrain.accept(this); intelligence()}.show(); return }; val message=label("Preparing local intelligence…").apply { setPadding(dp(24),dp(20),dp(24),dp(20)) }; val d=android.app.AlertDialog.Builder(this).setTitle("Scene advice").setView(message).setNegativeButton("Close",null).create(); d.show(); lifecycleScope.launch { try { LocalBrain.download(this@MainActivity){message.text=it}; message.text="Analyzing scene statistics…"; message.text=LocalBrain.answer(this@MainActivity,stats+". Suggest one camera adjustment.",emptyList()) } catch(e:Exception){ message.text=e.message?:"Model unavailable" } } }
 override fun onKeyDown(k:Int,e:KeyEvent):Boolean { if(prefs.getBoolean("volume",true)&&(k==KeyEvent.KEYCODE_VOLUME_UP||k==KeyEvent.KEYCODE_VOLUME_DOWN)){if(e.repeatCount==0)take();return true};return super.onKeyDown(k,e) }
 override fun onDestroy(){ handler.removeCallbacksAndMessages(null); provider?.unbindAll(); worker.shutdown(); super.onDestroy() }
}

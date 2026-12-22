package dev.syzweft.signingtest;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.*;
import android.net.Uri;
import android.view.*;
import android.widget.*;
import java.util.function.Consumer;
import java.util.concurrent.Executor;

/** Native, orientation-aware decoding. The original URI is never written to. */
final class PhotoEditor extends View {
    private final Bitmap image;
    private final boolean avatar;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final RectF crop = new RectF();
    private float x, y, lastX, lastY, zoom = 1;
    private int turns, ratio;
    private boolean flip;
    private final ScaleGestureDetector pinch;
    private final SeekBar scale;

    static Dialog open(Activity host, Uri uri, boolean avatar, Executor worker,
                       Runnable original, Consumer<Bitmap> apply) {
        Dialog dialog = new Dialog(host, android.R.style.Theme_Material_NoActionBar_Fullscreen);
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        LinearLayout body = new LinearLayout(host);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setBackgroundColor(Color.BLACK);
        int pad = SyzweftDesign.dp(host, 16);
        body.setPadding(pad,pad,pad,pad);
        body.setOnApplyWindowInsetsListener((v,i) -> {
            Insets safe = i.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(pad+safe.left,pad+safe.top,pad+safe.right,pad+safe.bottom);
            return WindowInsets.CONSUMED;
        });
        LinearLayout bar = new LinearLayout(host);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(button(host,"Cancel",dialog::dismiss));
        body.addView(bar);
        ProgressBar busy = new ProgressBar(host);
        body.addView(busy,new LinearLayout.LayoutParams(-2,-2));
        dialog.setContentView(body);
        dialog.show();
        worker.execute(() -> {
            try {
                Bitmap bitmap = ImageDecoder.decodeBitmap("file".equals(uri.getScheme())
                    ? ImageDecoder.createSource(new java.io.File(uri.getPath()))
                    : ImageDecoder.createSource(host.getContentResolver(),uri),
                    (decoder,info,src) -> {
                        int w=info.getSize().getWidth(), h=info.getSize().getHeight();
                        float factor=Math.min(1f,(avatar ? 1024f : 2560f)/Math.max(w,h));
                        decoder.setTargetSize(Math.max(1,Math.round(w*factor)),Math.max(1,Math.round(h*factor)));
                        decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    });
                host.runOnUiThread(() -> {
                    if (!dialog.isShowing()) { bitmap.recycle(); return; }
                    body.removeView(busy);
                    PhotoEditor editor = new PhotoEditor(host,bitmap,avatar);
                    bar.addView(new View(host),new LinearLayout.LayoutParams(0,1,1));
                    if (original!=null) bar.addView(button(host,"Original",()->{dialog.dismiss();original.run();}));
                    bar.addView(button(host,original==null && !avatar ? "Save copy" : "Apply",()->{
                        Bitmap output = editor.render();
                        dialog.dismiss();
                        apply.accept(output);
                    }));
                    body.addView(editor,new LinearLayout.LayoutParams(-1,0,1));
                    TextView hint = new TextView(host);
                    hint.setGravity(Gravity.CENTER);
                    hint.setText("Drag to frame  ·  Pinch to zoom");
                    hint.setTextColor(0xffbebec8);
                    body.addView(hint);
                    body.addView(editor.scale,new LinearLayout.LayoutParams(-1,SyzweftDesign.dp(host,42)));
                    LinearLayout tools = new LinearLayout(host);
                    tools.setGravity(Gravity.CENTER);
                    tools.addView(button(host,"Rotate",()->{editor.turns=(editor.turns+1)%4;editor.center();}));
                    tools.addView(button(host,"Flip",()->{editor.flip=!editor.flip;editor.x=-editor.x;editor.invalidate();}));
                    if (!avatar) {
                        String[] names={"Free","1:1","4:5","16:9"};
                        TextView aspect=button(host,"Free",()->{});
                        aspect.setOnClickListener(v->{
                            SpringEngine.Haptics.tick(v);
                            editor.ratio=(editor.ratio+1)%4;
                            aspect.setText(names[editor.ratio]);
                            editor.center();
                        });
                        tools.addView(aspect);
                    }
                    tools.addView(button(host,"Reset",()->{editor.turns=0;editor.flip=false;editor.center();}));
                    body.addView(tools);
                });
            } catch (Exception error) {
                host.runOnUiThread(()->{
                    if (!dialog.isShowing()) return;
                    dialog.dismiss();
                    if (original!=null) original.run();
                    else Toast.makeText(host,"Cannot read photo",Toast.LENGTH_SHORT).show();
                });
            }
        });
        return dialog;
    }

    private static TextView button(Activity a,String label,Runnable action) {
        TextView b = new TextView(a);
        SyzweftDesign.applyText(b,SyzweftDesign.BODY,SyzweftDesign.SEMIBOLD,SyzweftDesign.ACCENT_BRIGHT,false);
        b.setText(label);
        b.setGravity(Gravity.CENTER);
        int p=SyzweftDesign.dp(a,10);
        b.setPadding(p,0,p,0);
        b.setMinHeight(SyzweftDesign.dp(a,48));
        b.setBackground(SyzweftDesign.pressable(a,Color.TRANSPARENT,14,false));
        SpringEngine.attachPress(b);
        b.setOnClickListener(v->{SpringEngine.Haptics.tick(v);action.run();});
        return b;
    }

    private PhotoEditor(Activity a, Bitmap bitmap, boolean profile) {
        super(a);
        image=bitmap;
        avatar=profile;
        ratio=avatar?1:0;
        scale=new SeekBar(a);
        scale.setContentDescription("Zoom");
        scale.setMax(400);
        scale.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar b,int value,boolean user){zoom=1+value/100f;invalidate();}
            public void onStartTrackingTouch(SeekBar b){}
            public void onStopTrackingTouch(SeekBar b){}
        });
        pinch=new ScaleGestureDetector(a,new ScaleGestureDetector.SimpleOnScaleGestureListener(){
            public boolean onScale(ScaleGestureDetector d){
                scale.setProgress(Math.round((zoom*d.getScaleFactor()-1)*100));return true;
            }
        });
    }
    private void center(){x=y=0;scale.setProgress(0);invalidate();}
    private int widthPx(){return turns%2==0?image.getWidth():image.getHeight();}
    private int heightPx(){return turns%2==0?image.getHeight():image.getWidth();}
    private void drawPhoto(Canvas canvas,float w,float h) {
        float s=Math.max(w/widthPx(),h/heightPx())*zoom;
        float dx=Math.max(0,(widthPx()*s/w-1)/2), dy=Math.max(0,(heightPx()*s/h-1)/2);
        x=Math.max(-dx,Math.min(dx,x));y=Math.max(-dy,Math.min(dy,y));
        canvas.save();
        canvas.translate(w*(.5f+x),h*(.5f+y));
        canvas.scale(flip?-s:s,s);
        canvas.rotate(turns*90);
        canvas.drawBitmap(image,-image.getWidth()/2f,-image.getHeight()/2f,paint);
        canvas.restore();
    }
    private float aspect(){return ratio==0?(float)widthPx()/heightPx():ratio==1?1:ratio==2?.8f:16f/9;}
    @Override protected void onDraw(Canvas canvas){
        if(getWidth()==0||getHeight()==0)return;
        float w=Math.min(getWidth(),getHeight()*aspect()), h=w/aspect();
        crop.set(0,0,w,h);
        canvas.save();
        canvas.translate((getWidth()-w)/2,(getHeight()-h)/2);
        if(avatar){
            Path clip=new Path();clip.addOval(crop,Path.Direction.CW);canvas.clipPath(clip);
        } else canvas.clipRect(crop);
        drawPhoto(canvas,w,h);
        if(!avatar){
            paint.setColor(0x88ffffff);
            for(int i=1;i<=2;i++){
                canvas.drawLine(i*w/3,0,i*w/3,h,paint);
                canvas.drawLine(0,i*h/3,w,i*h/3,paint);
            }
            paint.setColor(Color.WHITE);
        }
        canvas.restore();
    }
    private Bitmap render(){
        float w=avatar?160:Math.min(widthPx(),heightPx()*aspect());
        Bitmap out=Bitmap.createBitmap(Math.max(1,Math.round(w)),Math.max(1,Math.round(w/aspect())),Bitmap.Config.ARGB_8888);
        drawPhoto(new Canvas(out),out.getWidth(),out.getHeight());
        return out;
    }
    @Override public boolean onTouchEvent(MotionEvent e){
        pinch.onTouchEvent(e);
        if(e.getActionMasked()==MotionEvent.ACTION_MOVE && e.getPointerCount()==1 && !crop.isEmpty()){
            x+=(e.getX()-lastX)/crop.width();y+=(e.getY()-lastY)/crop.height();invalidate();
        }
        int i=e.getActionMasked()==MotionEvent.ACTION_POINTER_UP && e.getActionIndex()==0?1:0;
        lastX=e.getX(i);lastY=e.getY(i);
        return true;
    }
}

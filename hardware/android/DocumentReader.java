package dev.syzweft.signingtest;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.pdf.PdfRenderer;
import android.os.ParcelFileDescriptor;
import android.text.SpannableStringBuilder;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.webkit.WebView;
import android.widget.*;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/** Only the authenticated attachment is opened. Markup is never loaded as a page. */
final class DocumentReader {
    private static final String TYPES = " txt md markdown csv tsv log json jsonl yaml yml toml ini conf xml html htm css scss js mjs cjs jsx ts tsx vue svelte py rs go java kt kts swift c h cc cpp hpp cs php rb sh bash zsh sql dart lua r pl scala gradle diff patch tex env properties svg ";
    private final Activity host;
    private final Dialog dialog;
    private final LinearLayout body, tools;
    private final FrameLayout stage;
    private final Executor worker;
    private final TextView status;
    private PdfRenderer pdf;
    private WebView svg;
    private int page;
    private volatile boolean closed;
    private boolean rendering;

    static boolean supports(JSONObject file) {
        String ext = extension(file);
        long bytes = file.optLong("length");
        return bytes > 0 && ("pdf".equals(ext) ? bytes <= (64L<<20)
            : bytes <= (1L<<20) && ext.matches("[a-z]+") && TYPES.contains(" "+ext+" "));
    }

    private static String extension(JSONObject file) {
        String name = file.optString("name");
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot+1).toLowerCase(Locale.ROOT);
    }

    private int dp(int n) { return SyzweftDesign.dp(host,n); }

    private TextView label(String text) {
        TextView v = new TextView(host);
        SyzweftDesign.applyText(v,SyzweftDesign.SECONDARY,SyzweftDesign.MEDIUM,SyzweftDesign.TEXT_PRIMARY,false);
        v.setText(text);
        v.setGravity(Gravity.CENTER);
        return v;
    }

    private ImageButton icon(int resource,String title,Runnable run) {
        ImageButton b = new ImageButton(host);
        b.setImageDrawable(SyzweftDesign.icon(host,resource,Color.WHITE));
        b.setContentDescription(title);
        b.setBackground(SyzweftDesign.pressable(host,Color.TRANSPARENT,24,false));
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(48),dp(48)));
        SpringEngine.attachPress(b);
        b.setOnClickListener(v->{SpringEngine.Haptics.tick(v);run.run();});
        return b;
    }

    DocumentReader(Activity activity, Executor executor, String target, JSONObject message) {
        host=activity;
        worker=executor;
        JSONObject file=message.optJSONObject("attachment");
        String ext=extension(file);
        dialog=new Dialog(host,android.R.style.Theme_Material_NoActionBar_Fullscreen);
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        body=new LinearLayout(host);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setBackgroundColor(Color.BLACK);
        body.setOnApplyWindowInsetsListener((v,insets)->{
            android.graphics.Insets safe=insets.getInsets(android.view.WindowInsets.Type.systemBars()|android.view.WindowInsets.Type.displayCutout());
            v.setPadding(safe.left,safe.top,safe.right,safe.bottom);
            return android.view.WindowInsets.CONSUMED;
        });
        LinearLayout top=new LinearLayout(host);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(icon(R.drawable.chat_back,"Close document",dialog::dismiss));
        TextView name=label(file.optString("name"));
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        name.setGravity(Gravity.START);
        top.addView(name,new LinearLayout.LayoutParams(0,-2,1));
        body.addView(top);
        stage=new FrameLayout(host);
        stage.setBackgroundColor(0xff111114);
        status=label("Opening…");
        stage.addView(status);
        body.addView(stage,new LinearLayout.LayoutParams(-1,0,1));
        tools=new LinearLayout(host);
        tools.setGravity(Gravity.CENTER);
        body.addView(tools);
        dialog.setContentView(body);
        dialog.setOnDismissListener(d->{
            closed=true;
            stage.removeAllViews();
            tools.removeAllViews();
            if(svg!=null){svg.destroy();svg=null;}
            worker.execute(()->{if(pdf!=null)pdf.close();});
        });
        dialog.show();
        worker.execute(()->{
            if(closed)return;
            try {
                String request=new JSONObject().put("target",target).put("id",message.getString("id"))
                    .put("outgoing",message.optBoolean("outgoing")).put("author",message.opt("author"))
                    .put("document",true).toString();
                if ("pdf".equals(ext)) {
                    openPdf(request);
                    return;
                }
                byte[] data=new byte[file.getInt("length")];
                try(LocalVideo.Source input=new LocalVideo.Source(request,data.length)) {
                    for(int i=0;i<data.length;) {
                        if(closed)return;
                        int n=input.readAt(i,data,i,data.length-i);
                        if(n<=0)throw new java.io.IOException();
                        i+=n;
                    }
                }
                String text=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
                if(text.indexOf(0)>=0)throw new java.io.IOException();
                host.runOnUiThread(()->{
                    if(closed)return;
                    stage.removeAllViews();
                    if("svg".equals(ext)) showVector(data);
                    else showText(text,ext);
                });
            } catch(Exception e){ fail(); }
        });
    }

    void dismiss(){dialog.dismiss();}

    private void fail(){
        host.runOnUiThread(()->{
            if(closed)return;
            stage.removeAllViews();
            status.setText("Preview unavailable. Try saving the file or reconnecting to the sender.");
            stage.addView(status);
        });
    }

    private void showVector(byte[] data){
        svg=new WebView(host);
        svg.getSettings().setJavaScriptEnabled(false);
        svg.getSettings().setAllowFileAccess(false);
        svg.getSettings().setAllowContentAccess(false);
        svg.getSettings().setBlockNetworkLoads(true);
        svg.getSettings().setBuiltInZoomControls(true);
        svg.getSettings().setDisplayZoomControls(false);
        svg.setWebViewClient(new android.webkit.WebViewClient());
        String html="<meta name='viewport' content='width=device-width'><body style='margin:0;background:#eee'>"
            +"<img style='width:100%;height:100%;object-fit:contain' src='data:image/svg+xml;base64,"
            +android.util.Base64.encodeToString(data,android.util.Base64.NO_WRAP)+"'>";
        svg.loadDataWithBaseURL(null,html,"text/html","utf-8",null);
        stage.addView(svg);
    }

    private void showText(String text,String ext){
        ScrollView scroll=new ScrollView(host);
        TextView v=label(text);
        v.setGravity(Gravity.START);
        v.setPadding(dp(18),dp(18),dp(18),dp(30));
        v.setTextIsSelectable(true);
        v.setLineSpacing(dp(4),1f);
        if(ext.equals("md")||ext.equals("markdown")){
            SpannableStringBuilder styled=new SpannableStringBuilder(text);
            Matcher headings=Pattern.compile("(?m)^#{1,4} [^\\n]+").matcher(text);
            for(int i=0;i<1000 && headings.find();i++){
                styled.setSpan(new StyleSpan(Typeface.BOLD),headings.start(),headings.end(),33);
                styled.setSpan(new RelativeSizeSpan(1.25f),headings.start(),headings.end(),33);
            }
            v.setText(styled);
        }else if(!ext.equals("txt"))v.setTypeface(Typeface.MONOSPACE);
        scroll.addView(v);
        stage.addView(scroll);
        tools.addView(icon(R.drawable.chat_zoom,"Change text size",()->{
            float sp=v.getTextSize()/host.getResources().getDisplayMetrics().scaledDensity;
            v.setTextSize(sp>=21?14:sp+3);
        }));
    }

    // PdfRenderer needs a seekable descriptor. Unlink the scratch name before
    // writing any plaintext and close the last descriptor on dismissal.
    private void openPdf(String request) throws Exception {
        File tmp=MediaCache.temporary(host,".pdf");
        try(ParcelFileDescriptor fd=ParcelFileDescriptor.open(tmp,ParcelFileDescriptor.MODE_READ_WRITE)){
            if(!tmp.delete())throw new java.io.IOException();
            NativeTransfer.chatMediaPreview(request,fd.getFd());
            if(closed)return;
            ParcelFileDescriptor read=ParcelFileDescriptor.dup(fd.getFileDescriptor());
            try{pdf=new PdfRenderer(read);}catch(Exception e){read.close();throw e;}
        }finally{tmp.delete();}
        host.runOnUiThread(()->{
            if(closed)return;
            ImageButton previous=icon(R.drawable.chat_chevron_right,"Previous page",()->render(page-1));
            previous.setRotation(180);
            tools.addView(previous);
            tools.addView(label(""),new LinearLayout.LayoutParams(dp(112),-2));
            tools.addView(icon(R.drawable.chat_chevron_right,"Next page",()->render(page+1)));
            render(0);
        });
    }

    private void render(int index){
        if(closed||rendering||index<0||index>=pdf.getPageCount())return;
        rendering=true;
        page=index;
        ((TextView)tools.getChildAt(1)).setText((page+1)+" / "+pdf.getPageCount());
        worker.execute(()->{
            if(closed)return;
            try(PdfRenderer.Page p=pdf.openPage(index)){
                float s=2400f/Math.max(p.getWidth(),p.getHeight());
                Bitmap bitmap=Bitmap.createBitmap(Math.max(1,(int)(p.getWidth()*s)),Math.max(1,(int)(p.getHeight()*s)),Bitmap.Config.ARGB_8888);
                bitmap.eraseColor(Color.WHITE);
                p.render(bitmap,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                host.runOnUiThread(()->{
                    if(closed){bitmap.recycle();return;}
                    rendering=false;
                    stage.removeAllViews();
                    MediaCache.ZoomableImageView view=new MediaCache.ZoomableImageView(host,()->{});
                    stage.addView(view);
                    view.setBitmap(bitmap);
                });
            }catch(Exception error){host.runOnUiThread(()->rendering=false);fail();}
        });
    }
}

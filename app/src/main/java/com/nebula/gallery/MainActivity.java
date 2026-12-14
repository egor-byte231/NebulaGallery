package com.nebula.gallery;
import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.widget.*;
import android.view.*;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.util.Size;
import android.util.LruCache;
import java.util.*;

public class MainActivity extends Activity {
    private LinearLayout root; private final Map<String,List<Item>> groups = new TreeMap<>();
    private final java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newSingleThreadExecutor();
    private int generation; private String current = null;
    private static final String UNKNOWN="Скриншоти — джерело невідоме";
    private final java.util.concurrent.ExecutorService ocrWorker=java.util.concurrent.Executors.newSingleThreadExecutor();
    private volatile boolean analyzing=false, stopAnalysis=false;
    private TextView analysisStatus;
    private boolean autoPaused=false;
    private android.content.SharedPreferences manual(){return getSharedPreferences("manual_sources",MODE_PRIVATE);}
    private boolean active=true;
    private android.content.SharedPreferences results(){return getSharedPreferences("screenshot_ocr_v4",MODE_PRIVATE);}
    private String cacheKey(Item i){return i.uri+"|"+i.bytes+"|"+i.name+"|"+i.path;}
    private final java.util.concurrent.ExecutorService thumbs = java.util.concurrent.Executors.newFixedThreadPool(3);
    private final LruCache<String,Bitmap> cache = new LruCache<String,Bitmap>(24*1024*1024){protected int sizeOf(String k,Bitmap b){return b.getByteCount();}};
    private final Set<Uri> selected=new HashSet<>();
    private int mode=0; private TextView selectionLabel;
    private ArrayList<Uri> trashQueue; private int trashDone, trashBatch; private boolean trashAwaiting;
    private AlertDialog trashProgress; private ProgressBar trashBar; private TextView trashStatus;
    private final int BG=0xff10121b, PANEL=0xff222638, INK=0xfff5f4ff, MUTED=0xffaeb4ca, ACCENT=0xffa99aff;
    static class Item { final Uri uri; final String name, path; final long bytes; final boolean video; Item(Uri u,String n,String p,long b,boolean v){uri=u;name=n;path=p;bytes=b;video=v;} }
    @Override public void onCreate(Bundle b){super.onCreate(b); showHome(); requestAccess();}
    @Override protected void onResume(){super.onResume(); active=true; if(trashQueue==null)scan();}
    @Override protected void onPause(){active=false;super.onPause();}
    @Override protected void onDestroy(){stopAnalysis=true;worker.shutdownNow();thumbs.shutdownNow();ocrWorker.shutdownNow();super.onDestroy();}
    private void requestAccess(){ if(Build.VERSION.SDK_INT>=33){ if(checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES)!=PackageManager.PERMISSION_GRANTED || checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO)!=PackageManager.PERMISSION_GRANTED){ if(Build.VERSION.SDK_INT>=34)requestPermissions(new String[]{Manifest.permission.READ_MEDIA_IMAGES,Manifest.permission.READ_MEDIA_VIDEO,Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED},1);else requestPermissions(new String[]{Manifest.permission.READ_MEDIA_IMAGES,Manifest.permission.READ_MEDIA_VIDEO},1); }}else if(checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)!=PackageManager.PERMISSION_GRANTED)requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE},1); }
    @Override public void onRequestPermissionsResult(int r,String[] p,int[] g){super.onRequestPermissionsResult(r,p,g);scan();}
    // Xiaomi/HyperOS often appends the foreground package to the screenshot filename.
    private static String screenshotPackageSource(String name){
        String n=name.toLowerCase(Locale.ROOT);
        java.util.regex.Matcher m=java.util.regex.Pattern.compile("(?:^|[_-])((?:[a-z][a-z0-9_]*\\.)+[a-z][a-z0-9_]*)(?:[ _-]\\(?[0-9]+\\)?)?\\.(?:jpg|jpeg|png|webp)$").matcher(n);
        if(!m.find())return "";
        String p=m.group(1);
        if(p.equals("org.telegram.messenger")||p.startsWith("org.telegram.messenger.")||p.equals("org.telegram.plus")||p.equals("org.thunderdog.challegram")||p.equals("com.exteragram.messenger")||p.equals("xyz.nextalone.nagram")||p.equals("com.ayugram.messenger")||p.equals("org.telegram.messenger.web"))return "Telegram";
        if(p.equals("com.whatsapp")||p.equals("com.whatsapp.w4b"))return "WhatsApp";
        if(p.equals("com.instagram.android"))return "Instagram";
        if(p.equals("com.openai.chatgpt"))return "ChatGPT";
        if(p.equals("com.android.chrome"))return "Chrome";
        if(p.equals("com.nebula.gallery"))return "Nebula Gallery";
        if(p.equals("com.cxinventor.file.explorer"))return "Cx File Explorer";
        if(p.equals("com.twitter.android"))return "X";
        if(p.equals("com.discord"))return "Discord";
        if(p.equals("com.google.android.youtube"))return "YouTube";
        return "";
    }
    private static String classify(String path,String owner,String name){String p=("/"+path).toLowerCase(Locale.ROOT), o=owner.toLowerCase(Locale.ROOT), n=name.toLowerCase(Locale.ROOT);boolean screen=p.contains("/screenshots/")||p.contains("/screenshot/")||n.startsWith("screenshot");if(screen)return "Скриншоти — джерело невідоме"; if(o.equals("org.telegram.messenger")||o.startsWith("org.telegram.messenger.")||p.contains("/telegram/")||p.contains("/telegram images/")||p.contains("/telegram video/")||p.contains("/android/media/org.telegram.messenger"))return "Telegram";if(o.equals("com.whatsapp")||o.equals("com.whatsapp.w4b")||p.contains("/whatsapp/"))return "WhatsApp";if(o.equals("com.instagram.android")||p.contains("/instagram/"))return "Instagram";if(p.contains("/dcim/camera/"))return "Камера";if(o.equals("com.android.chrome"))return "Chrome";if(p.contains("/download/"))return "Завантаження — джерело невідоме";return "Інші / невідомі";}
    private void scan(){ final int token=++generation;worker.execute(()->{Map<String,List<Item>> result=new TreeMap<>();String error=null;try{for(String volume:MediaStore.getExternalVolumeNames(this)){read(MediaStore.Images.Media.getContentUri(volume),false,result);read(MediaStore.Video.Media.getContentUri(volume),true,result);}}catch(Exception e){error="Не вдалося прочитати всі файли: "+e.getClass().getSimpleName();}final String msg=error;runOnUiThread(()->{if(isDestroyed()||token!=generation)return;groups.clear();groups.putAll(result);if(current==null)showHome();else showGroup(current);if(msg!=null)Toast.makeText(this,msg,Toast.LENGTH_LONG).show();if(active&&!autoPaused&&!analyzing&&trashQueue==null)startAnalysis(false);});});}
    private void read(Uri base,boolean video,Map<String,List<Item>> result){String[] columns={"_id","_display_name","relative_path","_size","owner_package_name"};Cursor c;try{c=getContentResolver().query(base,columns,null,null,null);}catch(IllegalArgumentException e){c=getContentResolver().query(base,Arrays.copyOf(columns,4),null,null,null);}if(c==null)return;try(Cursor q=c){while(q.moveToNext()){String name=Objects.toString(q.getString(1),""),path=Objects.toString(q.getString(2),""),owner=q.getColumnCount()>4?Objects.toString(q.getString(4),""):"";Item item=new Item(ContentUris.withAppendedId(base,q.getLong(0)),name,path,q.getLong(3),video);String group=classify(path,owner,name);if(UNKNOWN.equals(group)&&!video){String verified=manual().getString(cacheKey(item),"");String guess=results().getString(cacheKey(item),"");if(!verified.isEmpty())group=verified+" · скриншоти (перевірено)";else {String named=screenshotPackageSource(name);if(!named.isEmpty())group=named+" · скриншоти (за назвою файлу)";else if(!guess.isEmpty()&&!guess.equals("unknown"))group=guess+" · скриншоти (ймовірно)";}}result.computeIfAbsent(group,k->new ArrayList<>()).add(item);}}}
    private int dp(float n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private GradientDrawable shape(int color,int radius){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));return d;}
    private GradientDrawable gradient(int a,int b,int radius){GradientDrawable d=new GradientDrawable(GradientDrawable.Orientation.TL_BR,new int[]{a,b});d.setCornerRadius(dp(radius));return d;}
    private TextView txt(String s,int sp,int color,boolean bold){TextView t=new TextView(this);t.setText(s);t.setTextSize(sp);t.setTextColor(color);if(bold)t.setTypeface(null,Typeface.BOLD);return t;}
    private void layout(String title){getWindow().setStatusBarColor(BG);getWindow().setNavigationBarColor(BG);root=new LinearLayout(this);root.setOrientation(1);root.setBackgroundColor(BG);root.setPadding(dp(16),dp(12),dp(16),dp(8));setContentView(root);TextView t=txt(title,28,INK,true);t.setPadding(0,dp(8),0,dp(10));root.addView(t);}
    private void label(LinearLayout l,String s){TextView t=txt(s,13,MUTED,false);t.setPadding(0,dp(6),0,dp(10));l.addView(t);}
    private TextView chip(String s,Runnable r){TextView b=txt(s,14,INK,true);b.setGravity(Gravity.CENTER);b.setPadding(dp(12),dp(12),dp(12),dp(12));b.setBackground(shape(PANEL,18));b.setOnClickListener(v->r.run());return b;}
    private void button(LinearLayout l,String s,Runnable r){TextView b=chip(s,r);LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.setMargins(0,dp(4),0,dp(6));l.addView(b,p);}
    private String size(List<Item> list){long bytes=0;for(Item i:list)bytes+=Math.max(0,i.bytes);return android.text.format.Formatter.formatFileSize(this,bytes);}
    private void thumbnail(ImageView view,Item item){String key=item.uri.toString();view.setTag(key);view.setImageDrawable(null);Bitmap existing=cache.get(key);if(existing!=null){view.setImageBitmap(existing);return;}thumbs.execute(()->{if(!key.equals(view.getTag()))return;try{Bitmap b=getContentResolver().loadThumbnail(item.uri,new Size(256,256),null);cache.put(key,b);runOnUiThread(()->{if(!isDestroyed()&&key.equals(view.getTag()))view.setImageBitmap(b);});}catch(Exception ignored){}});}
    private ImageView image(){ImageView i=new ImageView(this);i.setScaleType(ImageView.ScaleType.CENTER_CROP);i.setBackground(shape(0xff30364b,16));i.setClipToOutline(true);return i;}
    private GridView grid(int cols){GridView g=new GridView(this);g.setNumColumns(cols);g.setVerticalSpacing(dp(8));g.setHorizontalSpacing(dp(8));g.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);g.setClipToPadding(false);root.addView(g,new LinearLayout.LayoutParams(-1,0,1));return g;}
    private String glyph(String s){if(s.equals("Telegram"))return "➤";if(s.equals("Instagram"))return "◎";if(s.equals("WhatsApp"))return "◉";if(s.equals("Камера"))return "◈";if(s.startsWith("Скриншоти"))return "▣";return "▤";}
    private void showHome(){current=null;selected.clear();mode=0;layout("Nebula Gallery");List<Item> all=new ArrayList<>();for(List<Item> a:groups.values())all.addAll(a);TextView hero=txt("Ваша медіатека\n"+all.size()+" файлів  •  "+size(all),19,INK,true);hero.setPadding(dp(20),dp(18),dp(20),dp(18));hero.setBackground(gradient(0xff53478e,0xff293a69,24));hero.setElevation(dp(5));root.addView(hero);label(root,"Джерела  ·  Фото та відео");button(root,"↻  Оновити / дозволи",()->{requestAccess();scan();});button(root,analyzing?"Зупинити аналіз скриншотів":"Розпізнати скриншоти",()->{if(analyzing){stopAnalysis=true;autoPaused=true;return;}startAnalysis();});analysisStatus=txt(analyzing?"Аналіз триває…":"Розпізнавання локальне, результати ймовірні",12,MUTED,false);root.addView(analysisStatus);List<String> keys=new ArrayList<>(groups.keySet());GridView g=grid(2);g.setAdapter(new BaseAdapter(){public int getCount(){return keys.size();}public Object getItem(int p){return keys.get(p);}public long getItemId(int p){return p;}public View getView(int p,View old,android.view.ViewGroup parent){String k=keys.get(p);List<Item> a=groups.get(k);LinearLayout card=new LinearLayout(MainActivity.this);card.setOrientation(1);card.setPadding(dp(8),dp(8),dp(8),dp(10));card.setBackground(gradient(0xff30354b,0xff202436,22));card.setElevation(dp(4));ImageView cover=image();card.addView(cover,new LinearLayout.LayoutParams(-1,dp(108)));if(!a.isEmpty())thumbnail(cover,a.get(a.size()-1));TextView title=txt(glyph(k)+"  "+k,15,INK,true);title.setMaxLines(2);title.setPadding(dp(4),dp(8),dp(4),0);card.addView(title);TextView sub=txt(a.size()+"  •  "+size(a),12,MUTED,false);sub.setPadding(dp(4),dp(4),0,0);card.addView(sub);return card;}});g.setOnItemClickListener((p,v,pos,id)->showGroup(keys.get(pos)));if(keys.isEmpty())label(root,"Немає доступних файлів. Перевірте дозволи.");}
    private void open(Item i){try{Intent intent=new Intent(Intent.ACTION_VIEW);intent.setDataAndType(i.uri,i.video?"video/*":"image/*");intent.setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);startActivity(intent);}catch(Exception e){Toast.makeText(this,"Не вдалося відкрити файл",Toast.LENGTH_SHORT).show();}}
    private void showGroup(String g){if(!g.equals(current)){selected.clear();mode=0;}current=g;layout(g);if(g.endsWith("(ймовірно)")||g.endsWith("(за назвою файлу)"))label(root,"Джерело визначено автоматично. Перевірте фото перед видаленням.");List<Item> list=new ArrayList<>(groups.getOrDefault(g,Collections.emptyList()));Collections.reverse(list);List<Item> visible=mode==0?list:filter(list,mode==2);button(root,"‹  Усі джерела",this::showHome);if(UNKNOWN.equals(g))button(root,"Розпізнати скриншоти",()->{if(!analyzing)startAnalysis();});label(root,list.size()+" файлів  •  "+size(list));LinearLayout tabs=new LinearLayout(this);root.addView(tabs);String[] names={"Усі","Фото","Відео"};for(int j=0;j<3;j++){final int m=j;TextView b=chip(names[j],()->{mode=m;selected.clear();showGroup(g);});if(mode==j)b.setBackground(gradient(0xff6656b8,0xff49417d,18));LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,-2,1);lp.setMargins(dp(2),0,dp(2),dp(6));tabs.addView(b,lp);}selectionLabel=txt("",13,MUTED,false);root.addView(selectionLabel);Runnable refresh=()->selectionLabel.setText(selected.isEmpty()?"Утримуйте фото для вибору":"Вибрано: "+selected.size());refresh.run();button(root,"У кошик…",()->{List<Item> target=new ArrayList<>();for(Item i:visible)if(selected.isEmpty()||selected.contains(i.uri))target.add(i);if((g.endsWith("(ймовірно)")||g.endsWith("(за назвою файлу)"))&&selected.isEmpty()){Toast.makeText(this,"Спочатку виберіть перевірені скриншоти",Toast.LENGTH_LONG).show();return;}confirm(target);});if(UNKNOWN.equals(g)||g.contains("· скриншоти"))button(root,"Вказати джерело вибраних",()->{if(selected.isEmpty()){Toast.makeText(this,"Спочатку виберіть скриншоти",Toast.LENGTH_SHORT).show();return;}List<Item> target=new ArrayList<>();for(Item i:visible)if(selected.contains(i.uri))target.add(i);String[] sources={"Telegram","WhatsApp","Instagram","ChatGPT","Chrome","Інше"};new AlertDialog.Builder(this).setTitle("Підтвердити джерело "+target.size()+" файлів").setItems(sources,(d,w)->{android.content.SharedPreferences.Editor ed=manual().edit();for(Item i:target)ed.putString(cacheKey(i),sources[w]);ed.apply();selected.clear();scan();}).setNegativeButton("Скасувати",null).show();});GridView grid=grid(3);BaseAdapter adapter=new BaseAdapter(){public int getCount(){return visible.size();}public Object getItem(int p){return visible.get(p);}public long getItemId(int p){return p;}public View getView(int p,View old,android.view.ViewGroup parent){FrameLayout tile;ImageView im;TextView badge;if(old==null){tile=new FrameLayout(MainActivity.this);tile.setLayoutParams(new AbsListView.LayoutParams(-1,dp(112)));im=image();tile.addView(im,new FrameLayout.LayoutParams(-1,-1));badge=txt("",12,INK,true);badge.setPadding(dp(6),dp(4),dp(6),dp(4));badge.setBackground(shape(0xcc10121b,10));FrameLayout.LayoutParams bp=new FrameLayout.LayoutParams(-2,-2,Gravity.TOP|Gravity.RIGHT);bp.setMargins(0,dp(4),dp(4),0);tile.addView(badge,bp);}else{tile=(FrameLayout)old;im=(ImageView)tile.getChildAt(0);badge=(TextView)tile.getChildAt(1);}Item i=visible.get(p);thumbnail(im,i);boolean checked=selected.contains(i.uri);badge.setText(checked?"✓":i.video?"▶":"");badge.setVisibility(checked||i.video?View.VISIBLE:View.GONE);im.setAlpha(checked?0.55f:1f);return tile;}};grid.setAdapter(adapter);if(!g.endsWith("(ймовірно)")&&!g.endsWith("(за назвою файлу)")){TextView selectAll=chip("Вибрати всі / скинути",()->{if(selected.size()==visible.size())selected.clear();else{selected.clear();for(Item i:visible)selected.add(i.uri);}adapter.notifyDataSetChanged();refresh.run();});root.addView(selectAll,root.indexOfChild(grid));}grid.setOnItemClickListener((p,v,pos,id)->{Item i=visible.get(pos);if(selected.isEmpty())open(i);else{if(!selected.add(i.uri))selected.remove(i.uri);adapter.notifyDataSetChanged();refresh.run();}});grid.setOnItemLongClickListener((p,v,pos,id)->{Item i=visible.get(pos);if(!selected.add(i.uri))selected.remove(i.uri);adapter.notifyDataSetChanged();refresh.run();return true;});}
    private static String normalized(String s){return java.text.Normalizer.normalize(s.toLowerCase(Locale.ROOT),java.text.Normalizer.Form.NFD).replaceAll("\\p{M}+","").replaceAll("[^\\p{L}\\p{N}]+","");}
    private static boolean near(String raw,String phrase){
        String s=normalized(raw), p=normalized(phrase); if(s.contains(p))return true;
        if(p.length()<12)return false;
        int limit=p.length()>=20?2:1;
        for(int off=0;off<s.length();off++){
            if(s.charAt(off)!=p.charAt(0))continue;
            for(int len=p.length()-limit;len<=p.length()+limit&&off+len<=s.length();len++){
                int[] a=new int[len+1];for(int j=0;j<=len;j++)a[j]=j;
                for(int i=1;i<=p.length();i++){int prev=a[0];a[0]=i;for(int j=1;j<=len;j++){int tmp=a[j];a[j]=Math.min(Math.min(a[j]+1,a[j-1]+1),prev+(p.charAt(i-1)==s.charAt(off+j-1)?0:1));prev=tmp;}}
                if(a[len]<=limit)return true;
            }
        }return false;
    }
    private static String recognizeSource(String raw){
        String s=raw==null?"":raw.toLowerCase(Locale.ROOT).replaceAll("\\s+"," ");
        // Prefer distinctive UI phrases. Generic chat language alone is insufficient.
        boolean tg=s.contains("last seen recently")||s.contains("last seen within a week")||s.contains("last seen within a month")||s.contains("saved messages")||s.contains("expired photo")||s.contains("telegram premium")||s.contains("telegram stars")||s.contains("secret chat")||s.contains("zapisane wiadomości")||s.contains("zapisane wiadomosci")||s.contains("zarchiwizowane czaty")||s.contains("telegram premium")||s.contains("zapisane wiadomo")||s.contains("ostatnio widziany niedawno")||s.contains("messages enregistrés")||s.contains("messages enregistres")||s.contains("discussions archivées")||s.contains("photo expirée")||s.contains("збережені повідомлення")||s.contains("архівовані чати")||s.contains("був нещодавно")||s.contains("була нещодавно")||s.contains("секретний чат")||s.contains("избранное")||s.contains("сохранённые сообщения")||s.contains("сохраненные сообщения")||s.contains("был недавно")||s.contains("была недавно")||s.contains("секретный чат");
        boolean wa=s.contains("messages and calls are end-to-end encrypted")||s.contains("whatsapp business")||s.contains("whatsapp calls")||s.contains("сквозным шифрованием")||s.contains("наскрізним шифруванням")||s.contains("chiffrés de bout en bout")||s.contains("szyfrowane od końca do końca");
        boolean ig=s.contains("view story")&&s.contains("send message")||s.contains("instagram")&&(s.contains("reels")||s.contains("followers")||s.contains("following"))||s.contains("instagram")&&(s.contains("abonnés")||s.contains("підписники")||s.contains("подписчики")||s.contains("obserwujący"));
        if(!tg)for(String phrase:new String[]{"zapisane wiadomości","zarchiwizowane czaty","saved messages","messages enregistrés","збережені повідомлення","сохраненные сообщения","архівовані чати","секретный чат","telegram premium"})if(near(s,phrase)){tg=true;break;}
        int n=(tg?1:0)+(wa?1:0)+(ig?1:0);
        return n==1?(tg?"Telegram":wa?"WhatsApp":"Instagram"):"unknown";
    }
    private com.googlecode.tesseract.android.TessBaseAPI initMultilingual() throws java.io.IOException {
        java.io.File dir=new java.io.File(getFilesDir(),"ocr-v1/tessdata");
        if(!dir.isDirectory()&&!dir.mkdirs())throw new java.io.IOException("OCR data directory");
        for(String lang:new String[]{"ukr","rus","eng","pol","fra"}){
            String name=lang+".traineddata";java.io.File out=new java.io.File(dir,name);
            if(!out.exists()||out.length()==0){
                java.io.File tmp=new java.io.File(dir,name+".tmp");
                try(java.io.InputStream in=getAssets().open("tessdata/"+name);java.io.OutputStream dest=new java.io.FileOutputStream(tmp)){
                    byte[] buf=new byte[32768];int n;while((n=in.read(buf))!=-1)dest.write(buf,0,n);
                }
                if(!tmp.renameTo(out))throw new java.io.IOException("OCR model copy");
            }
        }
        com.googlecode.tesseract.android.TessBaseAPI tess=new com.googlecode.tesseract.android.TessBaseAPI();
        if(!tess.init(dir.getParentFile().getAbsolutePath(),"ukr+rus+eng+pol+fra",com.googlecode.tesseract.android.TessBaseAPI.OEM_LSTM_ONLY)){tess.recycle();throw new java.io.IOException("OCR initialization");}
        tess.setPageSegMode(com.googlecode.tesseract.android.TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT);
        return tess;
    }
    private void startAnalysis(){autoPaused=false;startAnalysis(true);}
    private void startAnalysis(boolean retry){
        if(analyzing||trashQueue!=null)return;
        List<Item> pending=new ArrayList<>();
        for(Item i:groups.getOrDefault(UNKNOWN,Collections.emptyList()))if(!i.video&&(retry||!results().contains(cacheKey(i))))pending.add(i);
        if(pending.isEmpty()){if(retry)Toast.makeText(this,"Немає скриншотів для аналізу",Toast.LENGTH_SHORT).show();return;}
        analyzing=true;stopAnalysis=false;if(retry||current==null)showHome();
        ocrWorker.execute(()->{
            com.google.mlkit.vision.text.TextRecognizer recognizer=com.google.mlkit.vision.text.TextRecognition.getClient(com.google.mlkit.vision.text.latin.TextRecognizerOptions.DEFAULT_OPTIONS);
            int done=0, matched=0, errors=0;
            com.googlecode.tesseract.android.TessBaseAPI tess=null;
            try{
                try{tess=initMultilingual();}catch(Exception|LinkageError e){runOnUiThread(()->{if(!isDestroyed())Toast.makeText(this,"Tesseract недоступний; використовується ML Kit",Toast.LENGTH_LONG).show();});}
                for(Item i:pending){
                    if(stopAnalysis||Thread.currentThread().isInterrupted())break;
                    Bitmap bitmap=null;
                    try{
                        bitmap=android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(getContentResolver(),i.uri),(decoder,info,source)->{int w=info.getSize().getWidth(),h=info.getSize().getHeight();float scale=Math.min(1f,2400f/Math.max(w,h));decoder.setTargetSize(Math.max(1,Math.round(w*scale)),Math.max(1,Math.round(h*scale)));decoder.setAllocator(android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE);});
                        com.google.mlkit.vision.common.InputImage input=com.google.mlkit.vision.common.InputImage.fromBitmap(bitmap,0);
                        String raw=com.google.android.gms.tasks.Tasks.await(recognizer.process(input)).getText();
                        String guess=recognizeSource(raw);
                        if("unknown".equals(guess)&&tess!=null){tess.setImage(bitmap);try{guess=recognizeSource(raw+" "+tess.getUTF8Text());}finally{tess.clear();}}
                        results().edit().putString(cacheKey(i),guess).apply();
                        if(!"unknown".equals(guess))matched++;
                    }catch(InterruptedException e){Thread.currentThread().interrupt();break;}catch(Exception e){errors++;}
                    finally{if(bitmap!=null)bitmap.recycle();}
                    done++;
                    if(done%10==0||done==pending.size()){final int d=done,m=matched,e=errors;runOnUiThread(()->{if(!isDestroyed()&&current==null&&analysisStatus!=null)analysisStatus.setText("Аналіз: "+d+"/"+pending.size()+" · знайдено "+m+" · помилки "+e);});}
                }
            }catch(Exception e){errors++;runOnUiThread(()->{if(!isDestroyed())Toast.makeText(this,"Не вдалося запустити багатомовний OCR",Toast.LENGTH_LONG).show();});}finally{if(tess!=null)tess.recycle();recognizer.close();analyzing=false;final int d=done,m=matched,e=errors;runOnUiThread(()->{if(!isDestroyed()){if(e>0)autoPaused=true;Toast.makeText(this,"Перевірено "+d+", збігів "+m+", помилок "+e,Toast.LENGTH_LONG).show();scan();}});}
        });
    }
    private List<Item> filter(List<Item> l,boolean v){List<Item> a=new ArrayList<>();for(Item i:l)if(i.video==v)a.add(i);return a;}
    private void confirm(List<Item> list){
        if(list.isEmpty()||trashQueue!=null)return;
        LinkedHashSet<Uri> unique=new LinkedHashSet<>();for(Item i:list)unique.add(i.uri);final ArrayList<Uri> snapshot=new ArrayList<>(unique);
        new AlertDialog.Builder(this).setTitle("Перемістити в кошик?")
            .setMessage(snapshot.size()+" файлів · "+size(list)+". Буде оброблено "+((snapshot.size()+999)/1000)+" пакетів. Android може вимагати підтвердження кожного пакета. Серверні повідомлення не змінюються.")
            .setNegativeButton("Скасувати",null).setPositiveButton("Продовжити",(d,w)->{
                trashQueue=snapshot;trashDone=0;trashBatch=0;trashAwaiting=false;
                LinearLayout panel=new LinearLayout(this);panel.setOrientation(1);panel.setPadding(dp(24),dp(12),dp(24),dp(12));
                trashStatus=txt("",15,INK,false);panel.addView(trashStatus);
                trashBar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);trashBar.setMax(snapshot.size());panel.addView(trashBar);
                trashProgress=new AlertDialog.Builder(this).setTitle("Переміщення в кошик").setView(panel).setCancelable(false).setNegativeButton("Зупинити",null).create();
                trashProgress.setOnShowListener(x->trashProgress.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v->{if(!trashAwaiting)finishTrash("Зупинено");}));
                trashProgress.show();nextTrash();
            }).show();
    }
    private void nextTrash(){
        if(trashQueue==null||trashAwaiting)return;
        if(trashDone>=trashQueue.size()){finishTrash("Завершено");return;}
        trashBatch=Math.min(1000,trashQueue.size()-trashDone);
        trashBar.setProgress(trashDone);
        trashStatus.setText(trashDone+" / "+trashQueue.size()+" · "+(100L*trashDone/trashQueue.size())+"%\nПакет "+(trashDone/1000+1)+" з "+((trashQueue.size()+999)/1000));
        trashProgress.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
        try{
            PendingIntent p=MediaStore.createTrashRequest(getContentResolver(),new ArrayList<>(trashQueue.subList(trashDone,trashDone+trashBatch)),true);
            trashAwaiting=true;startIntentSenderForResult(p.getIntentSender(),2,null,0,0,0);
        }catch(Exception e){trashAwaiting=false;finishTrash("Помилка: "+e.getClass().getSimpleName());}
    }
    private void finishTrash(String reason){
        int done=trashDone,total=trashQueue==null?0:trashQueue.size();
        trashQueue=null;trashAwaiting=false;if(trashProgress!=null){trashProgress.dismiss();trashProgress=null;}
        selected.clear();scan();new AlertDialog.Builder(this).setTitle(reason).setMessage("Підтверджено переміщення: "+done+" / "+total+" файлів.").setPositiveButton("OK",null).show();
    }
    @Override protected void onActivityResult(int r,int c,Intent d){
        super.onActivityResult(r,c,d);
        if(r!=2)return;
        if(trashQueue==null){scan();return;}
        trashAwaiting=false;
        if(c!=RESULT_OK){finishTrash("Зупинено або відхилено");return;}
        trashDone+=trashBatch;trashBar.setProgress(trashDone);
        if(trashDone>=trashQueue.size()){finishTrash("Завершено");return;}
        trashStatus.setText(trashDone+" / "+trashQueue.size()+" · "+(100L*trashDone/trashQueue.size())+"%");
        trashProgress.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(true);
        new Handler(Looper.getMainLooper()).postDelayed(()->{if(!isDestroyed()&&trashQueue!=null&&!trashAwaiting)nextTrash();},1500);
    }
    @Override public void onBackPressed(){if(current!=null)showHome();else super.onBackPressed();}
}

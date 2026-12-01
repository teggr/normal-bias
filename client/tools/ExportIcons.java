import java.awt.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import javax.imageio.ImageIO;

/** Reproducible platform packaging; run from repository root with Java 21. */
public class ExportIcons {
    static final Path ROOT = Path.of("branding/icons");
    static final Path OUT = ROOT.resolve("generated");
    static final Color GRAPHITE = new Color(0x202124), SILVER = new Color(0xF3F3F1);
    static BufferedImage tape, small, mono, primary, light;
    public static void main(String[] args) throws Exception {
        tape = read("source/cassette-foreground.png");
        small = read("source/cassette-small.png");
        mono = tint(read("source/cassette-mono.png"), SILVER);
        validateAlpha(tape); validateAlpha(small); validateAlpha(mono);
        primary = tile(tape, 1024, GRAPHITE, .90);
        light = tile(tape, 1024, SILVER, .90);
        write(primary, "master/normal-bias-1024.png");
        write(light, "master/normal-bias-light-1024.png");
        write(tile(small,1024,GRAPHITE,.86), "master/normal-bias-upright-dark-1024.png");
        write(tile(small,1024,SILVER,.86), "master/normal-bias-upright-light-1024.png");
        write(fit(mono, 1024, .86), "master/normal-bias-monochrome-white.png");
        write(tint(fit(mono, 1024, .86), GRAPHITE), "master/normal-bias-monochrome-dark.png");
        // The pinned 7.0.282 native builder requires exactly 512px.
        ImageIO.write(scale(primary,512), "png", Path.of("client/common/icon.png").toFile());
        Path resources=Path.of("client/common/src/main/resources");Files.createDirectories(resources);
        ImageIO.write(scale(primary,192), "png", resources.resolve("normal-bias-login.png").toFile());
        for (int s : new int[]{16,32,48,64,128,180,192,256,512,1024}) {
            BufferedImage im = iconForSize(s);
            write(im,"png/normal-bias-"+s+".png");
        }
        write(scale(primary,180),"web/apple-touch-icon.png");
        for(int s:new int[]{192,512}) {
            write(scale(primary,s),"web/icon-"+s+".png");
            BufferedImage maskable=canvas(s,false);Graphics2D mg=graphics(maskable);
            mg.setColor(GRAPHITE);mg.fillRect(0,0,s,s);mg.drawImage(circleFit(tape,s,.39),0,0,null);mg.dispose();
            write(maskable,"web/icon-maskable-"+s+".png");
        }
        for(int s:new int[]{16,32,48}) write(tile(mono,s,GRAPHITE,.86),"web/favicon-"+s+".png");
        ico(OUT.resolve("web/favicon.ico"), new int[]{16,32,48});
        ios(); android(); preview();
        System.out.println("Exported Normal Bias icon family to "+OUT.toAbsolutePath());
    }
    static BufferedImage read(String p)throws IOException{return ImageIO.read(ROOT.resolve(p).toFile());}
    static BufferedImage iconForSize(int s){
        return s<=128?tile(s<=48?mono:small,s,GRAPHITE,.86):scale(primary,s);
    }
    static void validateAlpha(BufferedImage im) {
        long transparent=0,solid=0;
        for(int y=0;y<im.getHeight();y++)for(int x=0;x<im.getWidth();x++){
            int a=im.getRGB(x,y)>>>24;if(a<8)transparent++;if(a>240)solid++;
        }
        if(transparent<im.getWidth()*im.getHeight()/10 || solid<1000)
            throw new IllegalStateException("Source must contain real transparent margins and solid artwork");
        System.out.println("Source "+im.getWidth()+"x"+im.getHeight()+": transparent="+transparent+", solid="+solid);
    }
    static BufferedImage canvas(int s,boolean alpha){return new BufferedImage(s,s,alpha?BufferedImage.TYPE_INT_ARGB:BufferedImage.TYPE_INT_RGB);}
    static Graphics2D graphics(BufferedImage im){
        Graphics2D g=im.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_RENDERING,RenderingHints.VALUE_RENDER_QUALITY);
        return g;
    }
    static BufferedImage tint(BufferedImage im,Color color){
        BufferedImage out=new BufferedImage(im.getWidth(),im.getHeight(),BufferedImage.TYPE_INT_ARGB);
        for(int y=0;y<im.getHeight();y++)for(int x=0;x<im.getWidth();x++)
            out.setRGB(x,y,(im.getRGB(x,y)&0xff000000)|(color.getRGB()&0xffffff));
        return out;
    }
    static Rectangle bounds(BufferedImage im){
        int x0=im.getWidth(),y0=im.getHeight(),x1=0,y1=0;
        for(int y=0;y<im.getHeight();y++)for(int x=0;x<im.getWidth();x++)
            if((im.getRGB(x,y)>>>24)>8){x0=Math.min(x0,x);y0=Math.min(y0,y);x1=Math.max(x1,x);y1=Math.max(y1,y);}
        return new Rectangle(x0,y0,x1-x0+1,y1-y0+1);
    }
    static BufferedImage fit(BufferedImage im,int s,double fraction){
        BufferedImage out=canvas(s,true);Graphics2D g=graphics(out);Rectangle b=bounds(im);
        double f=s*fraction/Math.max(b.width,b.height);
        g.translate(s/2.0,s/2.0);g.scale(f,f);g.translate(-b.getCenterX(),-b.getCenterY());g.drawImage(im,0,0,null);g.dispose();return out;
    }
    static BufferedImage tile(BufferedImage im,int s,Color bg,double fraction){
        BufferedImage out=canvas(s,false);Graphics2D g=graphics(out);g.setColor(bg);g.fillRect(0,0,s,s);
        g.drawImage(fit(im,s,fraction),0,0,null);g.dispose();return out;
    }
    static BufferedImage scale(BufferedImage im,int s){
        BufferedImage out=canvas(s,im.getColorModel().hasAlpha());Graphics2D g=graphics(out);g.drawImage(im,0,0,s,s,null);g.dispose();return out;
    }
    static void write(BufferedImage im,String p)throws IOException{
        Path path=OUT.resolve(p);Files.createDirectories(path.getParent());ImageIO.write(im,"png",path.toFile());
    }
    static void text(String p,String value)throws IOException{
        Path path=OUT.resolve(p);Files.createDirectories(path.getParent());Files.writeString(path,value);
    }
    static void ico(Path p,int[] sizes)throws IOException{
        List<byte[]> pngs=new ArrayList<>();int offset=6+16*sizes.length;
        for(int s:sizes){ByteArrayOutputStream b=new ByteArrayOutputStream();ImageIO.write(tile(mono,s,GRAPHITE,.86),"png",b);pngs.add(b.toByteArray());}
        ByteBuffer header=ByteBuffer.allocate(offset).order(ByteOrder.LITTLE_ENDIAN);
        header.putShort((short)0).putShort((short)1).putShort((short)sizes.length);
        for(int i=0;i<sizes.length;i++){
            byte[] bytes=pngs.get(i);header.put((byte)sizes[i]).put((byte)sizes[i]).put((byte)0).put((byte)0).putShort((short)1).putShort((short)32).putInt(bytes.length).putInt(offset);offset+=bytes.length;
        }
        try(OutputStream stream=Files.newOutputStream(p)){stream.write(header.array());for(byte[] b:pngs)stream.write(b);}
    }
    static void ios()throws IOException{
        List<String> entries=new ArrayList<>();
        for(String spec:new String[]{"iphone:20:2","iphone:20:3","iphone:29:2","iphone:29:3","iphone:40:2","iphone:40:3","iphone:60:2","iphone:60:3","ipad:20:1","ipad:20:2","ipad:29:1","ipad:29:2","ipad:40:1","ipad:40:2","ipad:76:1","ipad:76:2","ipad:83.5:2","ios-marketing:1024:1"}){
            String[] a=spec.split(":");int s=(int)(Double.parseDouble(a[1])*Integer.parseInt(a[2]));
            String file="icon-"+a[0]+"-"+a[1]+"@"+a[2]+"x.png";
            write(iconForSize(s),"ios/AppIcon.appiconset/"+file);
            entries.add("{\"idiom\":\""+a[0]+"\",\"size\":\""+a[1]+"x"+a[1]+"\",\"scale\":\""+a[2]+"x\",\"filename\":\""+file+"\"}");
        }
        text("ios/AppIcon.appiconset/Contents.json","{\"images\":["+String.join(",",entries)+"],\"info\":{\"version\":1,\"author\":\"Normal Bias\"}}\n");
        write(primary,"ios/normal-bias-app-store-1024.png");
    }
    static BufferedImage adaptive(BufferedImage source,int s){
        return circleFit(source,s,32.0/108.0);
    }
    static BufferedImage circleFit(BufferedImage source,int s,double fraction){
        Rectangle b=bounds(source);double cx=b.getCenterX(),cy=b.getCenterY(),radius=0;
        for(int y=0;y<source.getHeight();y++)for(int x=0;x<source.getWidth();x++)
            if((source.getRGB(x,y)>>>24)>8)radius=Math.max(radius,Math.hypot(x-cx,y-cy));
        double f=(s*fraction)/radius;
        BufferedImage out=canvas(s,true);Graphics2D g=graphics(out);g.translate(s/2.0,s/2.0);g.scale(f,f);g.translate(-cx,-cy);g.drawImage(source,0,0,null);g.dispose();return out;
    }
    static void android()throws IOException{
        String[] densities={"mdpi","hdpi","xhdpi","xxhdpi","xxxhdpi"};double[] scales={1,1.5,2,3,4};
        for(int i=0;i<densities.length;i++){
            int size=(int)(48*scales[i]),layer=(int)(108*scales[i]);
            String p="android/res/mipmap-"+densities[i]+"/";
            write(iconForSize(size),p+"ic_launcher.png");
            write(adaptive(size<=128?small:tape,layer),p+"ic_launcher_foreground.png");
            write(adaptive(mono,layer),p+"ic_launcher_monochrome.png");
        }
        text("android/res/values/ic_launcher_background.xml","<resources><color name=\"ic_launcher_background\">#202124</color></resources>\n");
        String start="<adaptive-icon xmlns:android=\"http://schemas.android.com/apk/res/android\">\n  <background android:drawable=\"@color/ic_launcher_background\"/>\n  <foreground android:drawable=\"@mipmap/ic_launcher_foreground\"/>\n";
        text("android/res/mipmap-anydpi-v26/ic_launcher.xml",start+"</adaptive-icon>\n");
        text("android/res/mipmap-anydpi-v33/ic_launcher.xml",start+"  <monochrome android:drawable=\"@mipmap/ic_launcher_monochrome\"/>\n</adaptive-icon>\n");
        write(scale(primary,512),"android/normal-bias-play-store-512.png");
    }
    static void preview()throws IOException{
        BufferedImage sheet=new BufferedImage(1400,1280,BufferedImage.TYPE_INT_RGB);Graphics2D g=graphics(sheet);
        g.setColor(new Color(0xF5F2EB));g.fillRect(0,0,1400,1280);g.setColor(GRAPHITE);g.setFont(new Font("SansSerif",Font.BOLD,42));g.drawString("Normal Bias",60,72);
        g.setFont(new Font("SansSerif",Font.PLAIN,20));g.drawString("06 / Tilted tape — app icon family",60,110);
        BufferedImage[] images={primary,light,tile(mono,1024,GRAPHITE,.86)};
        String[] labels={"Detailed / tilted","Detailed light / tilted","Monochrome / upright"};
        for(int i=0;i<3;i++){int x=60+445*i;Shape old=g.getClip();g.clip(new RoundRectangle2D.Double(x,150,390,390,82,82));g.drawImage(images[i],x,150,390,390,null);g.setClip(old);g.setColor(GRAPHITE);g.drawString(labels[i],x,575);}
        g.drawString("Actual pixel sizes",60,640);int x=60;
        for(int s:new int[]{16,32,48,64,128,192}){g.drawImage(iconForSize(s),x,680,null);g.drawString(s+"px",x,680+s+30);x+=s+48;}
        g.drawString("Mask-safe artwork / circle, rounded square and squircle previews",60,950);
        for(int i=0;i<3;i++){
            int xx=870+i*155,yy=670;Shape shape=i==0?new Ellipse2D.Double(xx,yy,128,128):new RoundRectangle2D.Double(xx,yy,128,128,i==1?30:70,i==1?30:70);
            Shape old=g.getClip();g.clip(shape);g.setColor(GRAPHITE);g.fillRect(xx,yy,128,128);g.drawImage(adaptive(tape,128),xx,yy,null);g.setClip(old);
        }
        g.drawString("Upright small colour companions / 64–128px",60,1005);
        g.drawImage(tile(small,128,SILVER,.86),60,1040,null);g.drawImage(tile(small,128,GRAPHITE,.86),240,1040,null);
        g.setFont(new Font("SansSerif",Font.PLAIN,17));g.drawString("16–48px upright monochrome / 64–128px upright colour / above 128px detailed tilted",60,1230);
        g.dispose();write(sheet,"preview.png");
    }
}

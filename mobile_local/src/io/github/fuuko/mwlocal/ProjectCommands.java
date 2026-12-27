package io.github.fuuko.mwlocal;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.*;

/** Small read-only command language, no shell expansion or process running as MW's UID. */
final class ProjectCommands {
    static JSONObject run(File base,JSONObject args,AtomicBoolean stop)throws Exception{
        String source=args.getString("command");
        if(source.trim().isEmpty()||source.length()>12000)throw new IOException("命令过长或为空");
        File folder=LocalTools.resolve(base,args.optString("cwd","."));
        if(!folder.isDirectory())throw new IOException("请指定项目内目录");
        String[] lines=source.split("\\r?\\n");
        if(lines.length>80)throw new IOException("命令脚本限 80 行");
        StringBuilder out=new StringBuilder();long read=0;
        for(String line:lines){
            if(stop.get())throw new InterruptedIOException("已停止");
            if(line.trim().isEmpty()||line.trim().startsWith("#"))continue;
            String[] parts=line.trim().split("\\s+",2);
            String name=parts[0],arg=parts.length==2?parts[1]:".";
            File f=LocalTools.resolve(folder,arg);
            switch(name){
                case "pwd":out.append("./").append(base.toPath().relativize(folder.toPath()));break;
                case "ls":
                    String[] files=f.list();
                    if(files==null)throw new IOException("目录不可读");
                    java.util.Arrays.sort(files);
                    for(String file:files){out.append(file).append('\n');if(out.length()>48000)break;}
                    break;
                case "stat":
                    out.append(arg).append(f.isDirectory()?" directory":f.isFile()?" "+f.length()+" bytes":" missing");break;
                case "cat":
                case "wc":
                case "sha256sum":
                    if(!f.isFile()||(read+=f.length())>64L*1024*1024||name.equals("cat")&&f.length()>48000)
                        throw new IOException("文件不存在或超过读取上限");
                    MessageDigest md=MessageDigest.getInstance("SHA-256");
                    ByteArrayOutputStream text=new ByteArrayOutputStream();
                    long count=0,length=0;
                    try(InputStream in=Files.newInputStream(f.toPath(),LinkOption.NOFOLLOW_LINKS)){
                        byte[] buf=new byte[32768];int n;
                        while((n=in.read(buf))!=-1){
                            if(stop.get())throw new InterruptedIOException("已停止");
                            if((length+=n)>64L*1024*1024||name.equals("cat")&&length>48000)throw new IOException("读取超过上限");
                            if(name.equals("cat"))text.write(buf,0,n);
                            else if(name.equals("wc")){for(int i=0;i<n;i++)if(buf[i]==10)count++;}
                            else md.update(buf,0,n);
                        }
                    }
                    if(name.equals("cat"))out.append(text.toString(StandardCharsets.UTF_8.name()));
                    else if(name.equals("wc"))out.append(count).append(" lines ").append(length).append(" bytes ").append(arg);
                    else{
                        for(byte b:md.digest())out.append(Integer.toHexString(256+(b&255)).substring(1));
                        out.append("  ").append(arg);
                    }
                    break;
                default:throw new IOException("本机项目仅支持 pwd、ls、stat、cat、wc、sha256sum，每行一条。完整 Bash / Python 需单独授权 Termux。");
            }
            if(out.length()>48000)throw new IOException("输出过长，请缩小范围");
            out.append('\n');
        }
        return new JSONObject().put("ok",true).put("exitCode",0).put("output",out.toString());
    }
}

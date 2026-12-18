import java.nio.file.*;
import java.util.zip.*;
import jdk.internal.org.objectweb.asm.*;
import static jdk.internal.org.objectweb.asm.Opcodes.*;

public final class PatchClasses {
    static final String OWNER="ru/rpmarchive/sync/CatalogStatus", FIND="ru/rpmarchive/sync/Finding", MODELS="ru/rpmarchive/sync/CatalogModels", STATE=OWNER+"$State";
    public static void main(String[] args) throws Exception {
        try(ZipFile jar=new ZipFile(args[0])){
            for(String name:new String[]{OWNER,"ru/rpmarchive/sync/ArchiveApi"}){
                byte[] input=jar.getInputStream(jar.getEntry(name+".class")).readAllBytes();
                ClassReader reader=new ClassReader(input);
                ClassWriter writer=new ClassWriter(reader,0);
                boolean status=name.equals(OWNER);
                reader.accept(new ClassVisitor(ASM8,writer){
                    int patched;
                    public MethodVisitor visitMethod(int access,String method,String desc,String sig,String[] exceptions){
                        if(status&&(method.equals("sendable")||method.equals("state"))&&desc.startsWith("(L"+FIND+";)")){
                            patched++;
                            return super.visitMethod(access|ACC_PRIVATE,method+"Original",desc,sig,exceptions);
                        }
                        MethodVisitor mv=super.visitMethod(access,method,desc,sig,exceptions);
                        if(!status&&method.equals("upload"))return new MethodVisitor(ASM8,mv){
                            public void visitLdcInsn(Object value){
                                if("Каталог уже заполнен".equals(value))value="Нет доступных к отправке предметов. Проверьте индекс и данные.";
                                super.visitLdcInsn(value);
                            }
                        };
                        return mv;
                    }
                    public void visitEnd(){
                        if(status){
                            if(patched!=2)throw new IllegalStateException("Unexpected class layout");
                            String desc="(L"+FIND+";)Z";
                            MethodVisitor m=super.visitMethod(0,"sendable",desc,null,null);
                            m.visitCode();
                            m.visitVarInsn(ALOAD,1);
                            m.visitMethodInsn(INVOKESTATIC,MODELS,"indexed",desc,false);
                            Label ok=new Label();m.visitJumpInsn(IFNE,ok);
                            m.visitInsn(ICONST_0);m.visitInsn(IRETURN);
                            m.visitLabel(ok);m.visitFrame(F_SAME,0,null,0,null);
                            m.visitVarInsn(ALOAD,0);m.visitVarInsn(ALOAD,1);
                            m.visitMethodInsn(INVOKESPECIAL,OWNER,"sendableOriginal",desc,false);m.visitInsn(IRETURN);
                            m.visitMaxs(2,2);m.visitEnd();

                            String stateDesc="(L"+FIND+";)L"+STATE+";";
                            m=super.visitMethod(0,"state",stateDesc,null,null);m.visitCode();
                            Label original=new Label();
                            m.visitVarInsn(ALOAD,1);m.visitMethodInsn(INVOKEVIRTUAL,FIND,"done","()Z",false);m.visitJumpInsn(IFNE,original);
                            m.visitVarInsn(ALOAD,1);m.visitMethodInsn(INVOKEVIRTUAL,FIND,"conflict","()Z",false);m.visitJumpInsn(IFNE,original);
                            m.visitVarInsn(ALOAD,1);m.visitMethodInsn(INVOKESTATIC,MODELS,"indexed",desc,false);m.visitJumpInsn(IFNE,original);
                            m.visitFieldInsn(GETSTATIC,STATE,"CHECK","L"+STATE+";");m.visitInsn(ARETURN);
                            m.visitLabel(original);m.visitFrame(F_SAME,0,null,0,null);
                            m.visitVarInsn(ALOAD,0);m.visitVarInsn(ALOAD,1);m.visitMethodInsn(INVOKESPECIAL,OWNER,"stateOriginal",stateDesc,false);m.visitInsn(ARETURN);
                            m.visitMaxs(2,2);m.visitEnd();
                        }
                        super.visitEnd();
                    }
                },0);
                Path out=Path.of(args[1],name+".class");Files.createDirectories(out.getParent());Files.write(out,writer.toByteArray());
            }
        }
    }
}

package com.oniimediaworks.hearthgrid;
public final class KeepInventoryScope {
    private static final ThreadLocal<Boolean> ACTIVE=new ThreadLocal<>();
    public static boolean active(){return Boolean.TRUE.equals(ACTIVE.get());}
    public static void run(Runnable action){
        boolean already=active();ACTIVE.set(true);
        try{action.run();}finally{if(!already)ACTIVE.remove();}
    }
}

package com.oniimediaworks.hearthgrid.mixin;
final class KeepInventoryScope {
    private static final ThreadLocal<Boolean> ACTIVE=new ThreadLocal<>();
    static boolean active(){return Boolean.TRUE.equals(ACTIVE.get());}
    static void run(Runnable action){
        boolean already=active();ACTIVE.set(true);
        try{action.run();}finally{if(!already)ACTIVE.remove();}
    }
}

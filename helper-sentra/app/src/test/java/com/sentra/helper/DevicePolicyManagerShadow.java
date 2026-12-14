package android.app.admin;

/** DevicePolicyManager test double (Java subclass so runtime checkcasts succeed). */
public class DevicePolicyManagerShadow extends android.app.admin.DevicePolicyManager {
    public boolean deviceOwner = false;
    public boolean adminActive = true;
    public boolean packageSuspended = false;
    public boolean appHidden = false;

    /** Every setUninstallBlocked call, in order: "&lt;pkg&gt;:&lt;blocked&gt;" — observable policy mutations. */
    public final java.util.List<String> uninstallBlocks = new java.util.ArrayList<>();

    /** Kotlin-visible accessors (the IR const-evaluator chokes on the raw generic Java field). */
    public int uninstallBlockCount() { return uninstallBlocks.size(); }
    public String uninstallBlocksText() { return uninstallBlocks.toString(); }

    @Override public boolean isDeviceOwnerApp(String packageName) { return deviceOwner; }
    @Override public boolean isAdminActive(android.content.ComponentName admin) { return adminActive; }
    @SuppressWarnings("unused")
    @Override public boolean isPackageSuspended(android.content.ComponentName admin, String pkg)
            throws android.content.pm.PackageManager.NameNotFoundException { return packageSuspended; }
    @Override public String[] setPackagesSuspended(android.content.ComponentName admin,
            String[] packages, boolean suspended) {
        packageSuspended = suspended;
        return new String[0];
    }
    @Override public boolean isApplicationHidden(android.content.ComponentName admin, String pkg) { return appHidden; }
    @Override public boolean setApplicationHidden(android.content.ComponentName admin, String pkg, boolean hidden) {
        appHidden = hidden;
        return true;
    }
    @Override public void setUninstallBlocked(android.content.ComponentName admin, String pkg, boolean blocked) {
        uninstallBlocks.add(pkg + ":" + blocked);
    }
}

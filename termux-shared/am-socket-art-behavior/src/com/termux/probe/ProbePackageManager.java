package com.termux.probe;

import android.content.pm.PackageManager;

/** Minimal PackageManager fixture: only peer-uid naming is used by this probe. */
@SuppressWarnings({"deprecation", "rawtypes", "unchecked"})
final class ProbePackageManager extends PackageManager {
    @Override public String getNameForUid(int uid) { return Integer.toString(uid); }
    @Override public void addPackageToPreferred(java.lang.String p0) { }
    @Override public boolean addPermission(android.content.pm.PermissionInfo p0) { return false; }
    @Override public boolean addPermissionAsync(android.content.pm.PermissionInfo p0) { return false; }
    @Override public void addPreferredActivity(android.content.IntentFilter p0, int p1, android.content.ComponentName[] p2, android.content.ComponentName p3) { }
    @Override public boolean canRequestPackageInstalls() { return false; }
    @Override public java.lang.String[] canonicalToCurrentPackageNames(java.lang.String[] p0) { return null; }
    @Override public int checkPermission(java.lang.String p0, java.lang.String p1) { return 0; }
    @Override public int checkSignatures(int p0, int p1) { return 0; }
    @Override public int checkSignatures(java.lang.String p0, java.lang.String p1) { return 0; }
    @Override public void clearInstantAppCookie() { }
    @Override public void clearPackagePreferredActivities(java.lang.String p0) { }
    @Override public java.lang.String[] currentToCanonicalPackageNames(java.lang.String[] p0) { return null; }
    @Override public void extendVerificationTimeout(int p0, int p1, long p2) { }
    @Override public android.graphics.drawable.Drawable getActivityBanner(android.content.ComponentName p0) { return null; }
    @Override public android.graphics.drawable.Drawable getActivityBanner(android.content.Intent p0) { return null; }
    @Override public android.graphics.drawable.Drawable getActivityIcon(android.content.ComponentName p0) { return null; }
    @Override public android.graphics.drawable.Drawable getActivityIcon(android.content.Intent p0) { return null; }
    @Override public android.content.pm.ActivityInfo getActivityInfo(android.content.ComponentName p0, int p1) { return null; }
    @Override public android.graphics.drawable.Drawable getActivityLogo(android.content.ComponentName p0) { return null; }
    @Override public android.graphics.drawable.Drawable getActivityLogo(android.content.Intent p0) { return null; }
    @Override public java.util.List getAllPermissionGroups(int p0) { return null; }
    @Override public android.graphics.drawable.Drawable getApplicationBanner(android.content.pm.ApplicationInfo p0) { return null; }
    @Override public android.graphics.drawable.Drawable getApplicationBanner(java.lang.String p0) { return null; }
    @Override public int getApplicationEnabledSetting(java.lang.String p0) { return 0; }
    @Override public android.graphics.drawable.Drawable getApplicationIcon(android.content.pm.ApplicationInfo p0) { return null; }
    @Override public android.graphics.drawable.Drawable getApplicationIcon(java.lang.String p0) { return null; }
    @Override public android.content.pm.ApplicationInfo getApplicationInfo(java.lang.String p0, int p1) { return null; }
    @Override public java.lang.CharSequence getApplicationLabel(android.content.pm.ApplicationInfo p0) { return null; }
    @Override public android.graphics.drawable.Drawable getApplicationLogo(android.content.pm.ApplicationInfo p0) { return null; }
    @Override public android.graphics.drawable.Drawable getApplicationLogo(java.lang.String p0) { return null; }
    @Override public android.content.pm.ChangedPackages getChangedPackages(int p0) { return null; }
    @Override public int getComponentEnabledSetting(android.content.ComponentName p0) { return 0; }
    @Override public android.graphics.drawable.Drawable getDefaultActivityIcon() { return null; }
    @Override public android.graphics.drawable.Drawable getDrawable(java.lang.String p0, int p1, android.content.pm.ApplicationInfo p2) { return null; }
    @Override public java.util.List getInstalledApplications(int p0) { return null; }
    @Override public java.util.List getInstalledPackages(int p0) { return null; }
    @Override public java.lang.String getInstallerPackageName(java.lang.String p0) { return null; }
    @Override public byte[] getInstantAppCookie() { return null; }
    @Override public int getInstantAppCookieMaxBytes() { return 0; }
    @Override public android.content.pm.InstrumentationInfo getInstrumentationInfo(android.content.ComponentName p0, int p1) { return null; }
    @Override public android.content.Intent getLaunchIntentForPackage(java.lang.String p0) { return null; }
    @Override public android.content.Intent getLeanbackLaunchIntentForPackage(java.lang.String p0) { return null; }
    @Override public int[] getPackageGids(java.lang.String p0) { return null; }
    @Override public int[] getPackageGids(java.lang.String p0, int p1) { return null; }
    @Override public android.content.pm.PackageInfo getPackageInfo(android.content.pm.VersionedPackage p0, int p1) { return null; }
    @Override public android.content.pm.PackageInfo getPackageInfo(java.lang.String p0, int p1) { return null; }
    @Override public android.content.pm.PackageInstaller getPackageInstaller() { return null; }
    @Override public int getPackageUid(java.lang.String p0, int p1) { return 0; }
    @Override public java.lang.String[] getPackagesForUid(int p0) { return null; }
    @Override public java.util.List getPackagesHoldingPermissions(java.lang.String[] p0, int p1) { return null; }
    @Override public android.content.pm.PermissionGroupInfo getPermissionGroupInfo(java.lang.String p0, int p1) { return null; }
    @Override public android.content.pm.PermissionInfo getPermissionInfo(java.lang.String p0, int p1) { return null; }
    @Override public int getPreferredActivities(java.util.List p0, java.util.List p1, java.lang.String p2) { return 0; }
    @Override public java.util.List getPreferredPackages(int p0) { return null; }
    @Override public android.content.pm.ProviderInfo getProviderInfo(android.content.ComponentName p0, int p1) { return null; }
    @Override public android.content.pm.ActivityInfo getReceiverInfo(android.content.ComponentName p0, int p1) { return null; }
    @Override public android.content.res.Resources getResourcesForActivity(android.content.ComponentName p0) { return null; }
    @Override public android.content.res.Resources getResourcesForApplication(android.content.pm.ApplicationInfo p0) { return null; }
    @Override public android.content.res.Resources getResourcesForApplication(java.lang.String p0) { return null; }
    @Override public android.content.pm.ServiceInfo getServiceInfo(android.content.ComponentName p0, int p1) { return null; }
    @Override public java.util.List getSharedLibraries(int p0) { return null; }
    @Override public android.content.pm.FeatureInfo[] getSystemAvailableFeatures() { return null; }
    @Override public java.lang.String[] getSystemSharedLibraryNames() { return null; }
    @Override public java.lang.CharSequence getText(java.lang.String p0, int p1, android.content.pm.ApplicationInfo p2) { return null; }
    @Override public android.graphics.drawable.Drawable getUserBadgedDrawableForDensity(android.graphics.drawable.Drawable p0, android.os.UserHandle p1, android.graphics.Rect p2, int p3) { return null; }
    @Override public android.graphics.drawable.Drawable getUserBadgedIcon(android.graphics.drawable.Drawable p0, android.os.UserHandle p1) { return null; }
    @Override public java.lang.CharSequence getUserBadgedLabel(java.lang.CharSequence p0, android.os.UserHandle p1) { return null; }
    @Override public android.content.res.XmlResourceParser getXml(java.lang.String p0, int p1, android.content.pm.ApplicationInfo p2) { return null; }
    @Override public boolean hasSystemFeature(java.lang.String p0) { return false; }
    @Override public boolean hasSystemFeature(java.lang.String p0, int p1) { return false; }
    @Override public boolean isInstantApp() { return false; }
    @Override public boolean isInstantApp(java.lang.String p0) { return false; }
    @Override public boolean isPermissionRevokedByPolicy(java.lang.String p0, java.lang.String p1) { return false; }
    @Override public boolean isSafeMode() { return false; }
    @Override public java.util.List queryBroadcastReceivers(android.content.Intent p0, int p1) { return null; }
    @Override public java.util.List queryContentProviders(java.lang.String p0, int p1, int p2) { return null; }
    @Override public java.util.List queryInstrumentation(java.lang.String p0, int p1) { return null; }
    @Override public java.util.List queryIntentActivities(android.content.Intent p0, int p1) { return null; }
    @Override public java.util.List queryIntentActivityOptions(android.content.ComponentName p0, android.content.Intent[] p1, android.content.Intent p2, int p3) { return null; }
    @Override public java.util.List queryIntentContentProviders(android.content.Intent p0, int p1) { return null; }
    @Override public java.util.List queryIntentServices(android.content.Intent p0, int p1) { return null; }
    @Override public java.util.List queryPermissionsByGroup(java.lang.String p0, int p1) { return null; }
    @Override public void removePackageFromPreferred(java.lang.String p0) { }
    @Override public void removePermission(java.lang.String p0) { }
    @Override public android.content.pm.ResolveInfo resolveActivity(android.content.Intent p0, int p1) { return null; }
    @Override public android.content.pm.ProviderInfo resolveContentProvider(java.lang.String p0, int p1) { return null; }
    @Override public android.content.pm.ResolveInfo resolveService(android.content.Intent p0, int p1) { return null; }
    @Override public void setApplicationCategoryHint(java.lang.String p0, int p1) { }
    @Override public void setApplicationEnabledSetting(java.lang.String p0, int p1, int p2) { }
    @Override public void setComponentEnabledSetting(android.content.ComponentName p0, int p1, int p2) { }
    @Override public void setInstallerPackageName(java.lang.String p0, java.lang.String p1) { }
    @Override public void updateInstantAppCookie(byte[] p0) { }
    @Override public void verifyPendingInstall(int p0, int p1) { }
}

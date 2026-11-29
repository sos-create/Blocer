package ru.soscreate.blocer;

interface IPrivilegedAppManager {
    String setPackageEnabledState(String packageName, int state);
}

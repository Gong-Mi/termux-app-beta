public final class BoundaryDiff {
    private BoundaryDiff() {}

    // run.sh substitutes this predicate from LocalServerSocket.java at the
    // selected RED/GREEN commit. It is the production rejection condition.
    private static boolean javaRejects(int length) {
        return length __JAVA_REJECT_OPERATOR__ __JAVA_REJECT_VALUE__;
    }

    private static boolean nativeRejects(int chars) {
        return chars >= __NATIVE_BOUNDARY__;
    }

    public static void main(String[] args) {
        if (args.length != 1 || (!"RED".equals(args[0]) && !"GREEN".equals(args[0]))) {
            System.out.println("BOUNDARY_FAIL: expected RED or GREEN");
            System.exit(2);
        }
        int mismatches = 0;
        int firstMismatch = -1;
        for (int length = 90; length <= 120; length++) {
            boolean javaRejects = javaRejects(length);
            boolean nativeRejects = nativeRejects(length);
            if (javaRejects != nativeRejects) {
                if (firstMismatch == -1) firstMismatch = length;
                mismatches++;
                System.out.println(("RED".equals(args[0]) ? "OLD" : "NEW") +
                        "-MISMATCH len=" + length + " javaPasses=" + (!javaRejects) +
                        " nativePasses=" + (!nativeRejects));
            }
        }
        if ("RED".equals(args[0])) {
            boolean ok = mismatches == 1 && firstMismatch == 108;
            System.out.println("old mismatches vs native: " + mismatches +
                    " (expect 1: len=108)");
            System.out.println(ok
                    ? "BOUNDARY_RED_WITNESS: old Java gate admits len=108; native rejects it"
                    : "BOUNDARY_RED_FAIL: expected one mismatch at len=108");
            System.exit(ok ? 0 : 1);
        }
        boolean ok = mismatches == 0;
        System.out.println("new mismatches vs native: " + mismatches + " (expect 0)");
        System.out.println(ok
                ? "BOUNDARY_GREEN_WITNESS: Java gate and native boundary agree for 90..120"
                : "BOUNDARY_GREEN_FAIL: Java and native boundaries differ");
        System.exit(ok ? 0 : 1);
    }
}

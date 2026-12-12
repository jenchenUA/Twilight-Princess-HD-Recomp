// libtphd-notag-driver.so: runs a program with tagged heap pointers off (the setup app's linker, lld, aborts with
// "Pointer tag ... was truncated" when the app process that starts it has them on). The tagged-address mode is
// inherited across exec, and bionic picks the heap's tagging from it when the program starts.
// Usage: libtphd-notag-driver.so PROGRAM ARGS...
#include <stdio.h>
#include <sys/prctl.h>
#include <unistd.h>

#ifndef PR_SET_TAGGED_ADDR_CTRL
#define PR_SET_TAGGED_ADDR_CTRL 55
#endif

int main(int argc, char **argv) {
  if (argc < 2) {
    fprintf(stderr, "usage: %s PROGRAM ARGS...\n", argv[0]);
    return 2;
  }
  prctl(PR_SET_TAGGED_ADDR_CTRL, 0, 0, 0, 0);  // fails harmlessly where tagging was never on
  execv(argv[1], argv + 1);
  perror(argv[1]);
  return 127;
}

// Connect fixed native DTMB stages without a shell or large intermediate IQ files.
// A cancelled Android session kills this supervisor. No stage may outlive it.
#include <sys/prctl.h>
#include <sys/wait.h>
#include <unistd.h>
#include <signal.h>
#include <cstring>
#include <cerrno>
#include <cstdio>
#include <cstdint>
#include <fcntl.h>
#include <thread>
#include <semaphore.h>

// Hold up to 1.57 seconds while synchronization and FEC workers start. Apply
// backpressure when full, never silently discard chunks of a DTMB frame.
static int convert() {
    struct Block { size_t count; uint16_t samples[65536]; };
    constexpr size_t capacity=480;
    auto ring=new Block[capacity];
    sem_t freeSlots, ready;
    if(sem_init(&freeSlots,0,capacity) || sem_init(&ready,0,0)) return 2;
    auto acquire=[](sem_t* sem) {
        while(sem_wait(sem)) if(errno!=EINTR) _exit(2);
    };
    std::thread reader([&] {
        for(size_t i=0;;i=(i+1)%capacity) {
            acquire(&freeSlots);
            auto& b=ring[i];
            const size_t n=fread(b.samples,sizeof(uint16_t),65536,stdin);
            b.count=n;
            sem_post(&ready);
            if(!n) break;
        }
    });
    for(size_t i=0;;i=(i+1)%capacity) {
        acquire(&ready);
        auto& b=ring[i];
        if(!b.count) break;
        for(size_t k=0;k<b.count;k++) b.samples[k]<<=4;
        if(fwrite(b.samples,sizeof(uint16_t),b.count,stdout)!=b.count) _exit(1);
        sem_post(&freeSlots);
    }
    reader.join();
    delete[] ring;
    sem_destroy(&freeSlots);
    sem_destroy(&ready);
    return ferror(stdin) || fflush(stdout) ? 1 : 0;
}

int main(int argc,char** argv) {
    const pid_t parent=getpid();
    int input=0, children=0;
    for(int i=1;i<argc;) {
        int next=i;
        while(next<argc && strcmp(argv[next],"|")) ++next;
        bool last=next==argc;
        int fd[2];
        if(!last && pipe(fd)) return 2;
        argv[next]=nullptr;
        pid_t pid=fork();
        if(pid<0) return 2;
        if(!pid) {
            if(prctl(PR_SET_PDEATHSIG,SIGKILL) || getppid()!=parent) _exit(2);
            if(input) {
                if(dup2(input,0)<0) _exit(2);
                close(input);
            }
            if(!last) {
                close(fd[0]);
                if(dup2(fd[1],1)<0) _exit(2);
                close(fd[1]);
            }
            if(!strcmp(argv[i],"pluto12")) _exit(convert());
            execv(argv[i],argv+i);
            perror("DTMB exec");
            _exit(127);
        }
        ++children;
        close(input);
        // Keep stdin reserved so the next pipe cannot reuse descriptor zero.
        if(!input && !last && open("/dev/null",O_RDONLY)!=0) return 2;
        if(!last) {
            close(fd[1]);
            input=fd[0];
        }
        i=next+1;
    }
    close(0);
    while(children) {
        int status=0;
        if(wait(&status)<0) {if(errno==EINTR) continue; return 2;}
        --children;
        if(WIFEXITED(status) && WEXITSTATUS(status)!=0) return WEXITSTATUS(status);
        if(WIFSIGNALED(status) && WTERMSIG(status)!=SIGPIPE) return 3;
    }
    return 0;
}

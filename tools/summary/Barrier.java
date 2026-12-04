import com.sun.jdi.Bootstrap;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.request.EventRequest;
import java.nio.file.Files;
import java.nio.file.Path;

/** Test-only debugger. Suspend one thread at a compiled source line until released or killed. */
class Barrier {
    public static void main(String[] args) throws Exception {
        var connector = Bootstrap.virtualMachineManager().attachingConnectors().stream()
                .filter(c -> c.name().equals("com.sun.jdi.SocketAttach")).findFirst().orElseThrow();
        var config = connector.defaultArguments();
        config.get("hostname").setValue("127.0.0.1");
        config.get("port").setValue(args[0]);
        var vm = connector.attach(config);
        try {
            var type = vm.classesByName("com.javaee.aiservice.async." + args[1]).get(0);
            var location = type.locationsOfLine(Integer.parseInt(args[2])).get(0);
            var bp = vm.eventRequestManager().createBreakpointRequest(location);
            bp.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
            bp.enable();
            Path dir = Path.of(args[3]);
            Files.createFile(dir.resolve("ready"));
            while (true) {
                var events = vm.eventQueue().remove(120000);
                if (events == null) throw new IllegalStateException("barrier timeout");
                for (var event : events) {
                    if (event instanceof BreakpointEvent) {
                        Files.createFile(dir.resolve("hit"));
                        while (!Files.exists(dir.resolve("release"))) Thread.sleep(50);
                        return;
                    }
                }
                events.resume();
            }
        } finally {
            vm.dispose();
        }
    }
}

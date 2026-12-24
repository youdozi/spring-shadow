package pilot;

import java.lang.management.ManagementFactory;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import pilot.Model.Quote;
import pilot.Model.Summary;
import pilot.Model.UnknownCustomer;

@RestController
class Api {
    private final Operations operations;

    Api(Operations operations) {
        this.operations = operations;
    }

    @GetMapping("/customers/{id}/summary")
    Summary summary(@PathVariable int id) {
        return operations.summary(id);
    }

    @GetMapping("/customers/{id}/total")
    String total(@PathVariable int id) {
        return "{\"customerId\":" + id + ",\"totalCents\":" + operations.total(id) + "}";
    }

    @PostMapping("/quotes/{requestId}")
    String quote(@PathVariable String requestId, @RequestParam int unitPrice, @RequestParam int quantity,
                 @RequestParam boolean member) {
        long payable = operations.quote(new Quote(requestId, unitPrice, quantity, member));
        return "{\"requestId\":\"" + requestId + "\",\"payable\":" + payable + "}";
    }

    @ExceptionHandler
    ResponseEntity<Map<String, String>> unknown(UnknownCustomer failure) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", failure.getMessage()));
    }

    /** Any other failure of the original, such as no free connection. */
    @ExceptionHandler
    ResponseEntity<Map<String, String>> failed(RuntimeException failure) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", failure.getClass().getSimpleName()));
    }

    /** Collects garbage first, so successive readings show retained memory. */
    @PostMapping("/pilot/memory")
    Map<String, Object> memory() {
        System.gc();
        var memory = ManagementFactory.getMemoryMXBean();
        var threads = ManagementFactory.getThreadMXBean();
        var system = ManagementFactory.getOperatingSystemMXBean();
        long files = system instanceof com.sun.management.UnixOperatingSystemMXBean unix
                ? unix.getOpenFileDescriptorCount() : -1;
        return Map.of("heap", memory.getHeapMemoryUsage().getUsed(), "nonHeap", memory.getNonHeapMemoryUsage().getUsed(),
                "threads", threads.getThreadCount(), "files", files);
    }
}

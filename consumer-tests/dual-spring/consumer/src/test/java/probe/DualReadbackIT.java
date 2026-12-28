package probe;

import org.junit.jupiter.api.Test;

/** Explicitly selected only by the loopback Docker read-back check. */
class DualReadbackIT {
    @Test void sendSeparateBatchesAlongsideTheHostExporter() throws Exception {
        DualHostTest.verify(true, true, true, true);
    }
}

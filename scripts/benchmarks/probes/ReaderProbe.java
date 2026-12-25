import com.lavendercode.core.sse.SseEventReader;
import java.io.*;
import java.nio.charset.StandardCharsets;

class ReaderProbe {
    public static void main(String[] args) throws Exception {
        var cause = new IOException("disconnected");
        try (var reader = new SseEventReader(new InputStream() {
            public int read() throws IOException { throw cause; }
        })) {
            try {
                reader.hasNext();
                throw new AssertionError("missing transport error");
            } catch (RuntimeException e) {
                if (!(e instanceof UncheckedIOException) || e.getCause() != cause) throw new AssertionError(e);
            }
            if (reader.hasNext()) throw new AssertionError("retried failed stream");
        }
        try (var reader = new SseEventReader(new ByteArrayInputStream("data: last".getBytes(StandardCharsets.UTF_8)))) {
            if (!"last".equals(reader.next()) || reader.hasNext()) throw new AssertionError("partial EOF");
        }
    }
}

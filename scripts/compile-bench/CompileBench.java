import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/** In-process scalac timing driver for the derivation compile-time benchmark (REPORT §11c).
 *
 *  java -cp <scala3-compiler cp>:. CompileBench <classpath> <srcDir> <warmupRounds> <rounds> v1 v2 ...
 *
 *  Compiles <srcDir>/Use_<v>.scala against <classpath> (which holds the precompiled Types.scala),
 *  round-robin over the variants so JIT warm-up is shared fairly. Prints, per variant, every
 *  measured round (ms) and the bytecode bytes emitted. Round 0 of the first variant is the only
 *  "cold" compile; use rounds 0 / fresh JVMs (run.sh) for cold numbers.
 */
public class CompileBench {
  static Method process;

  static long compile(String cp, Path src, Path out) throws Exception {
    Files.createDirectories(out);
    String[] args = {"-classpath", cp, "-d", out.toString(), "-nowarn", src.toString()};
    long t0 = System.nanoTime();
    Object reporter = process.invoke(null, (Object) args);
    long ms = (System.nanoTime() - t0) / 1_000_000;
    boolean errs = (boolean) reporter.getClass().getMethod("hasErrors").invoke(reporter);
    if (errs) throw new IllegalStateException("compile failed: " + src);
    return ms;
  }

  static long bytes(Path dir) throws IOException {
    try (Stream<Path> s = Files.walk(dir)) {
      return s.filter(p -> p.toString().endsWith(".class")).mapToLong(p -> p.toFile().length()).sum();
    }
  }

  public static void main(String[] a) throws Exception {
    process = Class.forName("dotty.tools.dotc.Main").getMethod("process", String[].class);
    String cp = a[0];
    Path src = Paths.get(a[1]);
    int warm = Integer.parseInt(a[2]), rounds = Integer.parseInt(a[3]);
    List<String> vs = Arrays.asList(a).subList(4, a.length);
    Map<String, List<Long>> times = new LinkedHashMap<>();
    Map<String, Long> size = new LinkedHashMap<>();
    for (String v : vs) times.put(v, new ArrayList<>());
    Path tmp = Files.createTempDirectory("cbench");
    for (int r = 0; r < warm + rounds; r++) {
      for (String v : vs) {
        Path out = tmp.resolve(v + "-" + r);
        long ms = compile(cp, src.resolve("Use_" + v + ".scala"), out);
        if (r >= warm) times.get(v).add(ms);
        size.put(v, bytes(out));
      }
    }
    for (String v : vs) {
      List<Long> t = new ArrayList<>(times.get(v));
      Collections.sort(t);
      System.out.printf("RESULT variant=%s median_ms=%d min_ms=%d max_ms=%d bytecode_bytes=%d rounds=%s%n",
          v, t.get(t.size() / 2), t.get(0), t.get(t.size() - 1), size.get(v), times.get(v));
    }
  }
}

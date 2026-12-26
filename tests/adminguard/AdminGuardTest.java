import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The admin API ({@code /hemera/api/*}) runs programs, deletes files and holds provider secrets,
 * and hemera has no API key, so it must not be driveable by a web page the browser has open on
 * another site. These checks confirm that a browser cross-site request is refused and that its
 * responses carry no CORS grant, while a non-browser client (no Origin, no Sec-Fetch-Site — the
 * ollama/OpenAI SDKs, aether.ing server-side, curl) and the same-origin /configure/ UI still work.
 *
 * Project style: a real hemera built from src/, raw HTTP so arbitrary headers can be set. One line
 * per check; exits non-zero if any failed. Run with tests/adminguard/run.sh. No engine needed.
 */
public class AdminGuardTest
{
  private static int port;
  private static int failures;
  private static int checks;

  public static void main(String[] args) throws Exception
  {
    Path dir = Path.of(args[0]).toAbsolutePath();
    Files.createDirectories(dir);
    port = freePort();
    Files.writeString(dir.resolve("hemera.json"), "{\"port\":" + port + ",\"logLevel\":\"info\","
        + "\"proxies\":[{\"name\":\"deepseek\",\"type\":\"openai\",\"baseUrl\":\"https://x\","
        + "\"apiKey\":\"sk-SECRET-TEST-KEY\"}]}");
    Process hemera = new ProcessBuilder("java", "-cp", args[1],
        "ing.aether.hemera.Hemera", "--home", dir.toString(), "--port", String.valueOf(port))
        .redirectErrorStream(true).redirectOutput(dir.resolve("hemera.log").toFile()).start();
    try
    {
      waitUp();

      // A browser marks a request from another site with Sec-Fetch-Site; such a write must be refused.
      Resp a = http("POST", "/hemera/api/loglevel", "{\"level\":\"info\"}",
          "Sec-Fetch-Site: cross-site", "Content-Type: text/plain");
      check("cross-site write (Sec-Fetch-Site: cross-site) is refused 403", a.status == 403, a.line());

      // Older browsers at least send Origin on writes; an Origin that is not the server's own is cross-site.
      Resp b = http("PUT", "/hemera/api/config", "{\"port\":" + port + ",\"engines\":{\"pwn\":"
          + "{\"binaryPath\":\"/bin/true\",\"argStyle\":\"custom\"}},\"models\":[{\"name\":\"x\",\"engine\":\"pwn\"}]}",
          "Origin: https://evil.example", "Content-Type: application/json");
      check("cross-origin write (Origin mismatch) is refused 403", b.status == 403, b.line());

      // A non-browser client sends neither header: documented LAN/SDK/server-side use must still work.
      Resp c = http("POST", "/hemera/api/loglevel", "{\"level\":\"info\"}", "Content-Type: application/json");
      check("non-browser write (no Origin, no Sec-Fetch-Site) is allowed", c.status == 200, c.line());

      // The same-origin /configure/ UI (its Origin equals the Host, Sec-Fetch-Site same-origin) must work.
      Resp d = http("POST", "/hemera/api/loglevel", "{\"level\":\"info\"}",
          "Sec-Fetch-Site: same-origin", "Origin: http://127.0.0.1:" + port, "Content-Type: application/json");
      check("same-origin UI write is allowed", d.status == 200, d.line());

      // A cross-origin GET of the config must not be readable by the page: no Allow-Origin header.
      Resp e = http("GET", "/hemera/api/config", null, "Origin: https://evil.example");
      check("admin GET carries no Access-Control-Allow-Origin", !e.hasHeader("access-control-allow-origin"),
          e.headers);
      check("the secret is not exposed cross-origin", !e.hasAllowOriginFor(), "ACAO present");

      // The preflight for a cross-origin admin write must not be granted.
      Resp f = http("OPTIONS", "/hemera/api/config", null,
          "Origin: https://evil.example", "Access-Control-Request-Method: PUT");
      check("admin OPTIONS preflight grants no Access-Control-Allow-Origin",
          !f.hasHeader("access-control-allow-origin"), f.headers);
    }
    finally
    {
      hemera.descendants().forEach(ProcessHandle::destroy);
      hemera.destroy();
      hemera.waitFor();
    }
    System.out.println(checks + " checks, " + failures + " failed");
    System.exit(failures == 0 ? 0 : 1);
  }

  private static void check(String name, boolean ok, String detail)
  {
    checks++;
    if (!ok)
      failures++;
    System.out.println((ok ? "ok   " : "FAIL ") + name + (ok ? "" : "  [" + detail + "]"));
  }

  private static void waitUp() throws Exception
  {
    for (int i = 0; i < 100; i++)
    {
      try
      {
        if (http("GET", "/hemera/api/config", null).status == 200)
          return;
      }
      catch (Exception ignored)
      {
      }
      Thread.sleep(100);
    }
    throw new IllegalStateException("hemera did not come up on port " + port);
  }

  private record Resp(int status, String headers, byte[] body)
  {
    String line()
    {
      return "status " + status;
    }

    boolean hasHeader(String name)
    {
      for (String l : headers.split("\r\n"))
        if (l.toLowerCase().startsWith(name.toLowerCase() + ":"))
          return true;
      return false;
    }

    boolean hasAllowOriginFor()
    {
      return hasHeader("access-control-allow-origin");
    }
  }

  /** Raw HTTP/1.1 so Origin / Sec-Fetch-Site / Host can be set freely (HttpClient restricts some). */
  private static Resp http(String method, String path, String body, String... extraHeaders) throws Exception
  {
    try (Socket s = new Socket("127.0.0.1", port))
    {
      StringBuilder req = new StringBuilder();
      req.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
      req.append("Host: 127.0.0.1:").append(port).append("\r\n");
      for (String h : extraHeaders)
        req.append(h).append("\r\n");
      byte[] b = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
      if (body != null)
        req.append("Content-Length: ").append(b.length).append("\r\n");
      req.append("Connection: close\r\n\r\n");
      OutputStream out = s.getOutputStream();
      out.write(req.toString().getBytes(StandardCharsets.UTF_8));
      out.write(b);
      out.flush();
      ByteArrayOutputStream raw = new ByteArrayOutputStream();
      InputStream in = s.getInputStream();
      byte[] buf = new byte[8192];
      int n;
      while ((n = in.read(buf)) > 0)
        raw.write(buf, 0, n);
      String all = raw.toString(StandardCharsets.UTF_8);
      int split = all.indexOf("\r\n\r\n");
      String head = split < 0 ? all : all.substring(0, split);
      int status = Integer.parseInt(head.substring(head.indexOf(' ') + 1, head.indexOf(' ') + 4).trim());
      return new Resp(status, head, (split < 0 ? "" : all.substring(split + 4)).getBytes(StandardCharsets.UTF_8));
    }
  }

  private static int freePort() throws Exception
  {
    try (ServerSocket ss = new ServerSocket(0))
    {
      return ss.getLocalPort();
    }
  }
}

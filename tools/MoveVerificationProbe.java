import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import ru.caldavtask.protocol.MoveVerification;

/** Receives four base64-encoded strings on stdin; prints only the verification result. */
public final class MoveVerificationProbe {
    private static String line(BufferedReader reader) throws Exception {
        return new String(Base64.getDecoder().decode(reader.readLine()), StandardCharsets.UTF_8);
    }
    public static void main(String[] args) throws Exception {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII));
        String source = line(reader), target = line(reader), sourceName = line(reader), targetName = line(reader);
        System.out.println(MoveVerification.INSTANCE.preserves(source, target, sourceName, targetName, true));
    }
}

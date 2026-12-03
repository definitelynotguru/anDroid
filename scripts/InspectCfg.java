import java.io.File;
import java.util.TreeSet;
import tlc2.tool.impl.ModelConfig;
import tlc2.util.Vect;
import util.SimpleFilenameToStream;

public class InspectCfg {
    public static void main(String[] args) {
        if (args.length != 1) {
            System.err.println("Usage: InspectCfg <path-to-cfg>");
            System.exit(2);
        }
        File file = new File(args[0]).getAbsoluteFile();
        ModelConfig cfg = new ModelConfig(file.getAbsolutePath(), new SimpleFilenameToStream(file.getParent()));
        cfg.parse();
        System.out.println("CFG_INVARIANTS=" + sorted(cfg.getInvariants()));
        System.out.println("CFG_PROPERTIES=" + sorted(cfg.getProperties()));
    }

    private static String sorted(Vect values) {
        TreeSet<String> names = new TreeSet<>();
        for (int i = 0; i < values.size(); i++) {
            names.add(String.valueOf(values.elementAt(i)));
        }
        return String.join(" ", names);
    }
}

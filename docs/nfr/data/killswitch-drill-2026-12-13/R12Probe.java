import io.github.boyingliu01.whaleaudit.config.RuleConfigLoader;
import java.nio.file.*;
import java.util.Properties;

/** R12：关闭态 + 非法配置的启动期行为（issue #54 判据 4）。 */
public class R12Probe {
    static void run(String label, String content) throws Exception {
        try {
            Path cfg = Files.createTempFile("r12", ".properties");
            Files.write(cfg, content.getBytes());
            System.setProperty(RuleConfigLoader.SYS_PROP_CONFIG_PATH, cfg.toString());
            RuleConfigLoader loader = new RuleConfigLoader(new Properties());
            var cfgObj = loader.load().getAuditConfig();
            System.out.println(label + " => 启动成功, enabled=" + cfgObj.isEnabled());
        } catch (RuntimeException e) {
            System.out.println(label + " => fail-fast: " + e.getClass().getSimpleName()
                + ": " + String.valueOf(e.getMessage()).substring(0, Math.min(50, String.valueOf(e.getMessage()).length())));
        }
    }
    public static void main(String[] a) throws Exception {
        run("A 关闭态+非法enabled", "whale.audit.enabled=notabool\nwhale.audit.dbtype=mysql\nwhale.audit.env=dev\n");
        run("B 开启态+非法enabled", "whale.audit.enabled=notabool\nwhale.audit.dbtype=mysql\nwhale.audit.env=dev\nwhale.audit.shadow=true\n");
        run("C 关闭态+非法dbtype", "whale.audit.enabled=false\nwhale.audit.dbtype=nosuchdb\nwhale.audit.env=dev\n");
        run("D 合法关闭态", "whale.audit.enabled=false\nwhale.audit.dbtype=mysql\nwhale.audit.env=dev\n");
    }
}

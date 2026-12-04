package tw.bsos.hsmsigning.mail;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
class MailBootstrap implements ApplicationRunner {
    private final MailService mail;

    MailBootstrap(MailService mail) {
        this.mail = mail;
    }

    @Override
    public void run(ApplicationArguments args) {
        mail.seedTemplates();
    }
}

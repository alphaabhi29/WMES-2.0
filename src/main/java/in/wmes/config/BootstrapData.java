package in.wmes.config;
import in.wmes.domain.AppUser;
import in.wmes.repo.AppUserRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.password.PasswordEncoder;
@Configuration
public class BootstrapData {
 @Bean CommandLineRunner createBootstrapAdmin(AppUserRepository users,PasswordEncoder encoder,
  @Value("${WMES_BOOTSTRAP_USERNAME:}") String username,@Value("${WMES_BOOTSTRAP_PASSWORD:}") String password){
  return args->{
   if(users.count()==0 && !username.isBlank() && !password.isBlank()){
    users.save(new AppUser(username,encoder.encode(password),"ADMIN"));
    System.out.println("WMES: bootstrap administrator created from environment configuration.");
   } else if(users.count()==0) {
    System.out.println("WMES: no user exists yet. Set WMES_BOOTSTRAP_USERNAME and WMES_BOOTSTRAP_PASSWORD before first startup.");
   }
  };
 }
}

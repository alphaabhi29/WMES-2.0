package in.wmes.security;

import com.fasterxml.jackson.databind.*;
import in.wmes.repo.AppUserRepository;
import jakarta.servlet.http.*;
import java.util.*;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

@Component
public class ModulePermissionInterceptor implements HandlerInterceptor {
 private final AppUserRepository users; private final ObjectMapper mapper=new ObjectMapper();
 public ModulePermissionInterceptor(AppUserRepository users){this.users=users;}
 @Override public boolean preHandle(HttpServletRequest req,HttpServletResponse res,Object handler)throws Exception{
  String path=req.getRequestURI(); if(!path.startsWith("/api/")||path.startsWith("/api/me")||path.startsWith("/api/health")||path.startsWith("/api/csrf")||path.startsWith("/api/admin"))return true;
  Authentication auth=org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
  if(auth==null||!auth.isAuthenticated())return true;
  var opt=users.findByUsername(auth.getName());if(opt.isEmpty())return true;var user=opt.get();
  if("ADMIN".equalsIgnoreCase(user.getRole()))return true;
  String raw=user.getPermissionsJson();if(raw==null||raw.isBlank()||"{}".equals(raw.trim()))return true;JsonNode root=mapper.readTree(raw);
  String module=module(path);if(module==null)return true;
  String action=action(req.getMethod(),path);
  JsonNode rule=root.path(module);
  if(rule.path(action).asBoolean(false))return true;
  res.setStatus(HttpStatus.FORBIDDEN.value());res.setContentType("application/json");res.getWriter().write("{\"error\":\"You do not have permission to perform this action. Contact your administrator.\"}");return false;
 }
 private String module(String p){
  if(p.startsWith("/api/planning"))return "planning";
  if(p.startsWith("/api/master-data"))return "master";
  if(p.startsWith("/api/time-study"))return "time";
  if(p.startsWith("/api/incentives"))return "incentives";
  if(p.startsWith("/api/reports"))return "reports";
  if(p.startsWith("/api/machine-availability"))return "machines";
  if(p.startsWith("/api/falzoni/idle"))return "idle";
  if(p.startsWith("/api/shortage-excess"))return p.contains("/shortages")?"shortages":"inventory";
  if(p.startsWith("/api/sf"))return p.toLowerCase(Locale.ROOT).contains("cutting")?"cutting":"sf";
  return null;
 }
 private String action(String method,String path){
  String p=path.toLowerCase(Locale.ROOT);
  if(p.endsWith("/activate"))return "activate";if(p.endsWith("/deactivate"))return "activate";
  if(p.contains("/calculate")||p.contains("/recalculate"))return "recalculate";
  return switch(method){case "GET","HEAD"->"view";case "POST"->"add";case "PUT","PATCH"->"edit";case "DELETE"->"delete";default->"view";};
 }
}

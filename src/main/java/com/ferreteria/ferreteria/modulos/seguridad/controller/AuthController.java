package com.ferreteria.ferreteria.modulos.seguridad.controller;

import com.ferreteria.ferreteria.modulos.seguridad.dto.AuthResponseDTO;
import com.ferreteria.ferreteria.modulos.seguridad.dto.LoginRequestDTO;
import com.ferreteria.ferreteria.modulos.seguridad.repository.BitacoraRepository;
import com.ferreteria.ferreteria.modulos.seguridad.service.BitacoraService;
import com.ferreteria.ferreteria.modulos.seguridad.service.CorreoService;
import com.ferreteria.ferreteria.modulos.seguridad.service.UserDetailsServiceImpl;
import com.ferreteria.ferreteria.modulos.usuario.model.Usuario;
import com.ferreteria.ferreteria.modulos.usuario.repository.UsuarioRepository;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthenticationManager authenticationManager;
    private final UsuarioRepository usuarioRepository;
    private final PasswordEncoder passwordEncoder;
    private final CorreoService correoService;
    private final BitacoraRepository bitacoraRepository;
    private final BitacoraService bitacora;
    private final UserDetailsServiceImpl userDetailsService;
    private final SecurityContextRepository contextos = new HttpSessionSecurityContextRepository();

    @Value("${app.2fa.device-secret:sisfer-2fa-device-secret-key-2026}")
    private String deviceSecret;

    @Value("${server.servlet.session.cookie.secure:false}")
    private boolean cookieSecure;

    @Value("${server.servlet.session.cookie.same-site:lax}")
    private String cookieSameSite;

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<String, CodigoRecuperacion> codigos = new ConcurrentHashMap<>();

    public static final String CIERRE_REGISTRADO = "BITACORA_CIERRE_REGISTRADO";
    private static final String SESION_2FA_PENDIENTE = "SISFER_PENDING_2FA";
    private static final String COOKIE_DISPOSITIVO_2FA = "SISFER_TRUSTED_2FA";
    private static final int DIAS_CONFIANZA_DISPOSITIVO = 7;

    private static final int MINUTOS_VIGENCIA = 3;
    private static final int SEGUNDOS_ESPERA_REENVIO = 60;
    private static final int MAX_INTENTOS_CODIGO = 5;

    public AuthController(AuthenticationManager authenticationManager,
                          UsuarioRepository usuarioRepository,
                          PasswordEncoder passwordEncoder,
                          BitacoraRepository bitacoraRepository,
                          CorreoService correoService,
                          BitacoraService bitacora,
                          UserDetailsServiceImpl userDetailsService) {
        this.bitacora = bitacora;
        this.authenticationManager = authenticationManager;
        this.usuarioRepository = usuarioRepository;
        this.passwordEncoder = passwordEncoder;
        this.bitacoraRepository = bitacoraRepository;
        this.correoService = correoService;
        this.userDetailsService = userDetailsService;
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody LoginRequestDTO loginRequest,
                                   HttpServletRequest request,
                                   HttpServletResponse response) {
        try {
            Usuario porVencer = usuarioRepository.findByCuenta(loginRequest.getCuenta()).orElse(null);
            if (porVencer != null
                    && "PLAZO_FIJO".equalsIgnoreCase(porVencer.getTipoContrato())
                    && porVencer.getFecFin() != null
                    && porVencer.getFecFin().isBefore(LocalDate.now())
                    && "ACTIVO".equalsIgnoreCase(porVencer.getEstado())) {
                porVencer.setEstado("INACTIVO");
                usuarioRepository.save(porVencer);
                bitacora.registrarUsuario(porVencer.getIdUsuario(), "SEGURIDAD", "LOGIN_RECHAZADO",
                        "Intentó ingresar con el contrato vencido (" + porVencer.getFecFin() + "). La cuenta pasó a INACTIVO", false);
                return ResponseEntity.status(403).body(
                        "Su contrato ha finalizado y su cuenta quedó inactiva. Comuníquese con el administrador del negocio para renovarlo."
                );
            }

            Authentication authentication = authenticationManager.authenticate(
                    new UsernamePasswordAuthenticationToken(loginRequest.getCuenta(), loginRequest.getClave())
            );

            Usuario ingresado = usuarioRepository.findByCuenta(loginRequest.getCuenta()).orElse(null);
            if (ingresado == null) {
                return ResponseEntity.status(401).body("Usuario o contraseña incorrectos.");
            }

            String correo = normalizar(ingresado.getEmail());
            if (correo.isEmpty() || !correo.contains("@")) {
                return ResponseEntity.status(403).body(
                        "Su cuenta no tiene un correo electrónico registrado para la verificación en dos pasos. Comuníquese con el administrador."
                );
            }

            HttpSession session = request.getSession(true);

            // Si este equipo/navegador ya está marcado como confiable para este usuario, entra directo
            if (dispositivoConfiableValido(request, ingresado.getIdUsuario())) {
                return completarInicioSesion(ingresado, authentication, request, response);
            }

            // De lo contrario, NO se abre el SecurityContext todavía: se exige código por correo
            Desafio2FA desafio = (Desafio2FA) session.getAttribute(SESION_2FA_PENDIENTE);
            if (desafio != null && desafio.idUsuario.equals(ingresado.getIdUsuario())
                    && desafio.ultimoEnvio.plusSeconds(SEGUNDOS_ESPERA_REENVIO).isAfter(LocalDateTime.now())) {
                long faltan = Duration.between(LocalDateTime.now(),
                        desafio.ultimoEnvio.plusSeconds(SEGUNDOS_ESPERA_REENVIO)).getSeconds() + 1;
                return ResponseEntity.status(429).body(
                        "Ya se envió un código recientemente. Espere " + faltan + " segundos para solicitar otro."
                );
            }

            String codigo = String.format("%06d", RANDOM.nextInt(1_000_000));
            Desafio2FA nuevoDesafio = new Desafio2FA(ingresado.getIdUsuario(), ingresado.getCuenta(), correo, codigo);

            try {
                correoService.enviar(
                        ingresado.getEmail(),
                        "Código de verificación en dos pasos - La Solución Ferretera",
                        htmlCodigo2fa(ingresado.getNombres(), codigo)
                );
            } catch (Exception e) {
                log.error("No se pudo enviar el código 2FA a {}: {}", CorreoService.ocultar(correo), e.getMessage(), e);
                return ResponseEntity.status(502).body(
                        "No se pudo enviar el código de verificación al correo en este momento. Intente nuevamente."
                );
            }

            session.setAttribute(SESION_2FA_PENDIENTE, nuevoDesafio);

            AuthResponseDTO dto = new AuthResponseDTO(
                    ingresado.getCuenta(),
                    "Se envió un código de verificación a tu correo.",
                    List.of(),
                    true,
                    CorreoService.ocultar(correo)
            );
            return ResponseEntity.ok(dto);

        } catch (org.springframework.security.authentication.LockedException e) {
            registrarRechazo(loginRequest.getCuenta(), "Intentó ingresar con la cuenta BLOQUEADA");
            return ResponseEntity.status(403).body(
                    "Usuario bloqueado. Comunícate con el área de sistemas para la revisión."
            );
        } catch (org.springframework.security.authentication.DisabledException e) {
            registrarRechazo(loginRequest.getCuenta(), "Intentó ingresar con la cuenta INACTIVA");
            return ResponseEntity.status(403).body(
                    "Usuario inactivo. Comunícate con el administrador del negocio."
            );
        } catch (org.springframework.security.core.AuthenticationException e) {
            Usuario fallido = usuarioRepository.findByCuenta(loginRequest.getCuenta()).orElse(null);
            if (fallido != null && "ACTIVO".equalsIgnoreCase(fallido.getEstado())) {
                int intentos = (fallido.getNumIntentos() == null ? 0 : fallido.getNumIntentos()) + 1;
                fallido.setNumIntentos((short) intentos);
                if (intentos >= 3) {
                    fallido.setEstado("BLOQUEADO");
                    usuarioRepository.save(fallido);
                    bitacora.registrarUsuario(fallido.getIdUsuario(), "SEGURIDAD", "BLOQUEO",
                            "Cuenta bloqueada por 3 intentos fallidos de contraseña", false);
                    return ResponseEntity.status(403).body(
                            "Usuario bloqueado por intentos fallidos. Comunícate con el área de sistemas."
                    );
                }
                usuarioRepository.save(fallido);
                bitacora.registrarUsuario(fallido.getIdUsuario(), "SEGURIDAD", "LOGIN_FALLIDO",
                        "Contraseña incorrecta. Intento " + intentos + " de 3", false);
                return ResponseEntity.status(401).body(
                        "Usuario o contraseña incorrectos. Intento " + intentos + " de 3."
                );
            }
            return ResponseEntity.status(401).body("Usuario o contraseña incorrectos.");
        }
    }

    @PostMapping("/verificar-2fa")
    public ResponseEntity<?> verificar2fa(@RequestBody Map<String, Object> body,
                                          HttpServletRequest request,
                                          HttpServletResponse response) {
        HttpSession session = request.getSession(false);
        Desafio2FA desafio = session != null ? (Desafio2FA) session.getAttribute(SESION_2FA_PENDIENTE) : null;

        if (desafio == null) {
            return ResponseEntity.badRequest().body("No hay una verificación en dos pasos activa. Inicie sesión nuevamente.");
        }

        if (LocalDateTime.now().isAfter(desafio.vence)) {
            session.removeAttribute(SESION_2FA_PENDIENTE);
            return ResponseEntity.badRequest().body("El código venció. Inicie sesión nuevamente para solicitar uno nuevo.");
        }

        String codigoIngresado = body.get("codigo") == null ? "" : String.valueOf(body.get("codigo")).trim();
        boolean confiarDispositivo = body.get("confiarDispositivo") instanceof Boolean b ? b : true;

        if (!desafio.codigo.equals(codigoIngresado)) {
            int fallos = desafio.fallos.incrementAndGet();
            if (fallos >= MAX_INTENTOS_CODIGO) {
                session.removeAttribute(SESION_2FA_PENDIENTE);
                return ResponseEntity.badRequest().body("Demasiados intentos incorrectos. Inicie sesión nuevamente.");
            }
            return ResponseEntity.badRequest().body(
                    "Código incorrecto. Le quedan " + (MAX_INTENTOS_CODIGO - fallos) + " intentos."
            );
        }

        Usuario usuario = usuarioRepository.findById(desafio.idUsuario).orElse(null);
        if (usuario == null || !"ACTIVO".equalsIgnoreCase(usuario.getEstado())) {
            session.removeAttribute(SESION_2FA_PENDIENTE);
            return ResponseEntity.status(403).body("La cuenta no está disponible para iniciar sesión.");
        }

        session.removeAttribute(SESION_2FA_PENDIENTE);

        UserDetails userDetails = userDetailsService.loadUserByUsername(usuario.getCuenta());
        Authentication authentication = new UsernamePasswordAuthenticationToken(
                userDetails, null, userDetails.getAuthorities()
        );

        if (confiarDispositivo) {
            agregarCookieDispositivoConfiable(response, usuario.getIdUsuario());
        }

        return completarInicioSesion(usuario, authentication, request, response);
    }

    @PostMapping("/reenviar-2fa")
    public ResponseEntity<?> reenviar2fa(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        Desafio2FA desafio = session != null ? (Desafio2FA) session.getAttribute(SESION_2FA_PENDIENTE) : null;

        if (desafio == null) {
            return ResponseEntity.badRequest().body("No hay una verificación en dos pasos pendiente.");
        }

        if (desafio.ultimoEnvio.plusSeconds(SEGUNDOS_ESPERA_REENVIO).isAfter(LocalDateTime.now())) {
            long faltan = Duration.between(LocalDateTime.now(),
                    desafio.ultimoEnvio.plusSeconds(SEGUNDOS_ESPERA_REENVIO)).getSeconds() + 1;
            return ResponseEntity.status(429).body("Espere " + faltan + " segundos para reenviar el código.");
        }

        String nuevoCodigo = String.format("%06d", RANDOM.nextInt(1_000_000));
        Desafio2FA actualizado = desafio.conNuevoCodigo(nuevoCodigo);

        try {
            correoService.enviar(
                    actualizado.email,
                    "Nuevo código de verificación en dos pasos - La Solución Ferretera",
                    htmlCodigo2fa(actualizado.cuenta, nuevoCodigo)
            );
        } catch (Exception e) {
            log.error("Error al reenviar código 2FA a {}: {}", CorreoService.ocultar(actualizado.email), e.getMessage(), e);
            return ResponseEntity.status(502).body("No se pudo reenviar el código en este momento.");
        }

        session.setAttribute(SESION_2FA_PENDIENTE, actualizado);
        return ResponseEntity.ok("Nuevo código enviado.");
    }

    private ResponseEntity<AuthResponseDTO> completarInicioSesion(Usuario usuario,
                                                                   Authentication authentication,
                                                                   HttpServletRequest request,
                                                                   HttpServletResponse response) {
        usuario.setNumIntentos((short) 0);
        usuarioRepository.save(usuario);

        String rol = usuario.getRol() != null ? usuario.getRol().getCodigo() : "sin rol";
        bitacora.registrarUsuario(usuario.getIdUsuario(), "SEGURIDAD", "LOGIN",
                "Inició sesión con el rol " + rol, true);

        SecurityContext securityContext = SecurityContextHolder.createEmptyContext();
        securityContext.setAuthentication(authentication);
        SecurityContextHolder.setContext(securityContext);

        // Cambia solo la cookie de este navegador. La sesión de otro equipo sigue abierta.
        request.changeSessionId();
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.removeAttribute(SESION_2FA_PENDIENTE);
        }
        contextos.saveContext(securityContext, request, response);

        List<String> roles = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .collect(Collectors.toList());

        return ResponseEntity.ok(new AuthResponseDTO(
                authentication.getName(),
                "Inicio de sesión exitoso",
                roles,
                false,
                null
        ));
    }

    private boolean dispositivoConfiableValido(HttpServletRequest request, Integer idUsuario) {
        if (idUsuario == null || request.getCookies() == null) return false;
        for (Cookie cookie : request.getCookies()) {
            if (COOKIE_DISPOSITIVO_2FA.equals(cookie.getName())) {
                String valor = cookie.getValue();
                if (valor == null || !valor.contains(".")) return false;
                String[] partes = valor.split("\\.", 2);
                String payload = partes[0];
                String firma = partes[1];
                if (!firmarHmac(payload).equals(firma)) return false;

                try {
                    String decoded = new String(Base64.getUrlDecoder().decode(payload), StandardCharsets.UTF_8);
                    String[] campos = decoded.split(":");
                    if (campos.length != 2) return false;
                    Integer idCookie = Integer.parseInt(campos[0]);
                    long expEpochSecond = Long.parseLong(campos[1]);
                    return idUsuario.equals(idCookie) && Instant.now().getEpochSecond() < expEpochSecond;
                } catch (Exception ex) {
                    return false;
                }
            }
        }
        return false;
    }

    private void agregarCookieDispositivoConfiable(HttpServletResponse response, Integer idUsuario) {
        long expEpochSecond = Instant.now().plus(Duration.ofDays(DIAS_CONFIANZA_DISPOSITIVO)).getEpochSecond();
        String raw = idUsuario + ":" + expEpochSecond;
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        String firma = firmarHmac(payload);
        String cookieValue = payload + "." + firma;

        int maxAgeSegundos = (int) Duration.ofDays(DIAS_CONFIANZA_DISPOSITIVO).getSeconds();
        String sameSite = (cookieSameSite == null || cookieSameSite.isBlank()) ? "Lax" : cookieSameSite;
        StringBuilder sb = new StringBuilder();
        sb.append(COOKIE_DISPOSITIVO_2FA).append("=").append(cookieValue)
          .append("; Path=/; Max-Age=").append(maxAgeSegundos)
          .append("; HttpOnly; SameSite=").append(sameSite);
        if (cookieSecure) {
            sb.append("; Secure");
        }
        response.addHeader("Set-Cookie", sb.toString());
    }

    private String firmarHmac(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            SecretKeySpec secretKey = new SecretKeySpec(deviceSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
            mac.init(secretKey);
            byte[] rawHmac = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(rawHmac);
        } catch (Exception e) {
            throw new IllegalStateException("Error al firmar token de dispositivo confiable", e);
        }
    }

    /** Vuelve a leer el rol en la base y lo deja en la sesión abierta. No pide cerrar sesión. */
    @GetMapping("/renovar-permisos")
    public ResponseEntity<AuthResponseDTO> renovarPermisos(HttpServletRequest request,
                                                            HttpServletResponse response) {
        Authentication actual = SecurityContextHolder.getContext().getAuthentication();
        if (actual == null || !actual.isAuthenticated()
                || "anonymousUser".equals(String.valueOf(actual.getPrincipal()))) {
            return ResponseEntity.status(401).build();
        }
        UserDetails details = userDetailsService.loadUserByUsername(actual.getName());
        Authentication nueva = new UsernamePasswordAuthenticationToken(
                details, actual.getCredentials(), details.getAuthorities());
        SecurityContext contexto = SecurityContextHolder.createEmptyContext();
        contexto.setAuthentication(nueva);
        SecurityContextHolder.setContext(contexto);
        contextos.saveContext(contexto, request, response);
        List<String> roles = details.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .collect(Collectors.toList());
        return ResponseEntity.ok(new AuthResponseDTO(
                actual.getName(), "Permisos actualizados", roles, false, null));
    }

    @PostMapping("/logout")
    public ResponseEntity<String> logout(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        Authentication actual = SecurityContextHolder.getContext().getAuthentication();
        if (actual != null && actual.isAuthenticated() && !"anonymousUser".equals(actual.getName())) {
            usuarioRepository.findByCuenta(actual.getName()).ifPresent(u ->
                    bitacora.registrarUsuario(u.getIdUsuario(), "SEGURIDAD", "LOGOUT", "Cerró sesión", true));
        }
        if (session != null) {
            session.setAttribute(CIERRE_REGISTRADO, Boolean.TRUE);
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        return ResponseEntity.ok("Sesión cerrada exitosamente");
    }

    // ===================== RECUPERACIÓN DE CLAVE =====================

    @PostMapping("/solicitar-codigo")
    public ResponseEntity<String> solicitarCodigo(@RequestBody Map<String, String> body) {
        String email = normalizar(body.get("email"));
        if (email.isEmpty() || !email.contains("@")) {
            return ResponseEntity.badRequest().body("Ingrese un correo válido.");
        }

        List<Usuario> usuarios = usuarioRepository.findAllByEmailIgnoreCase(email);
        if (usuarios.isEmpty()) {
            return ResponseEntity.status(404).body("El correo no está registrado.");
        }
        if (usuarios.size() > 1) {
            log.warn("Recuperación rechazada: {} cuentas comparten el correo {}", usuarios.size(), CorreoService.ocultar(email));
            return ResponseEntity.status(409).body(
                    "Este correo está asociado a varias cuentas. Comuníquese con el área de sistemas.");
        }
        Usuario usuario = usuarios.get(0);

        CodigoRecuperacion previo = codigos.get(email);
        if (previo != null && previo.creado.plusSeconds(SEGUNDOS_ESPERA_REENVIO).isAfter(LocalDateTime.now())) {
            long faltan = Duration.between(LocalDateTime.now(),
                    previo.creado.plusSeconds(SEGUNDOS_ESPERA_REENVIO)).getSeconds() + 1;
            return ResponseEntity.status(429).body("Espere " + faltan + " segundos para pedir otro código.");
        }

        String codigo = String.format("%06d", RANDOM.nextInt(1_000_000));
        CodigoRecuperacion nuevo = new CodigoRecuperacion(codigo, usuario.getIdUsuario());
        codigos.put(email, nuevo);

        try {
            correoService.enviar(usuario.getEmail(),
                    "Código para recuperar tu clave - La Solución Ferretera",
                    htmlCodigo(usuario.getNombres(), codigo));
        } catch (Exception e) {
            codigos.remove(email, nuevo);
            log.error("No se pudo enviar el código de recuperación a {}: {}", CorreoService.ocultar(email), e.getMessage(), e);
            return ResponseEntity.status(502).body(
                    "No se pudo enviar el correo en este momento. Intente nuevamente en unos minutos.");
        }

        bitacora.registrarUsuario(usuario.getIdUsuario(), "SEGURIDAD", "SOLICITAR_CODIGO",
                "Pidió un código para recuperar la clave", true);
        return ResponseEntity.ok("Código enviado.");
    }

    @PostMapping("/validar-codigo")
    public ResponseEntity<String> validarCodigo(@RequestBody Map<String, String> body) {
        String error = verificarCodigo(normalizar(body.get("email")), texto(body.get("codigo")));
        return error == null ? ResponseEntity.ok("Código correcto.") : ResponseEntity.badRequest().body(error);
    }

    @PostMapping("/cambiar-clave")
    public ResponseEntity<String> cambiarClave(@RequestBody Map<String, String> body) {
        String email = normalizar(body.get("email"));
        String claveNueva = body.getOrDefault("claveNueva", "");

        String error = verificarCodigo(email, texto(body.get("codigo")));
        if (error != null) {
            return ResponseEntity.badRequest().body(error);
        }
        if (claveNueva.length() < 8 || !claveNueva.matches(".*[A-Z].*")
                || !claveNueva.matches(".*[0-9].*") || !claveNueva.matches(".*[^A-Za-z0-9].*")) {
            return ResponseEntity.badRequest().body(
                    "La clave debe tener mínimo 8 caracteres, una mayúscula, un número y un símbolo.");
        }

        CodigoRecuperacion guardado = codigos.get(email);
        if (guardado == null) {
            return ResponseEntity.badRequest().body("El código venció. Solicite uno nuevo.");
        }
        Usuario usuario = usuarioRepository.findById(guardado.idUsuario).orElse(null);
        if (usuario == null) {
            codigos.remove(email);
            return ResponseEntity.status(404).body("El correo no está registrado.");
        }

        usuario.setHashClave(passwordEncoder.encode(claveNueva));
        usuario.setNumIntentos((short) 0);
        usuarioRepository.save(usuario);
        codigos.remove(email);

        bitacora.registrarUsuario(usuario.getIdUsuario(), "SEGURIDAD", "RECUPERAR_CLAVE",
                "Cambió su clave con el código enviado al correo", true);

        return ResponseEntity.ok("Clave actualizada. Ya puede iniciar sesión.");
    }

    private void registrarRechazo(String cuenta, String detalle) {
        if (cuenta == null) return;
        usuarioRepository.findByCuenta(cuenta).ifPresent(u ->
                bitacora.registrarUsuario(u.getIdUsuario(), "SEGURIDAD", "LOGIN_RECHAZADO", detalle, false));
    }

    private String verificarCodigo(String email, String codigo) {
        CodigoRecuperacion guardado = codigos.get(email);
        if (guardado == null || LocalDateTime.now().isAfter(guardado.vence)) {
            codigos.remove(email);
            return "El código venció. Solicite uno nuevo.";
        }
        if (!guardado.codigo.equals(codigo)) {
            int fallos = guardado.fallos.incrementAndGet();
            if (fallos >= MAX_INTENTOS_CODIGO) {
                codigos.remove(email);
                return "Demasiados intentos. Solicite un código nuevo.";
            }
            return "Código incorrecto. Le quedan " + (MAX_INTENTOS_CODIGO - fallos) + " intentos.";
        }
        return null;
    }

    private static String normalizar(String email) {
        return email == null ? "" : email.trim().toLowerCase();
    }

    private static String texto(String valor) {
        return valor == null ? "" : valor.trim();
    }

    private static String htmlCodigo2fa(String nombres, String codigo) {
        return """
                <div style="background:#f4f4f5; padding:32px 12px; font-family:Arial, sans-serif;">
                  <div style="max-width:460px; margin:auto; background:#ffffff; border-radius:12px; overflow:hidden; box-shadow:0 2px 8px rgba(0,0,0,.06);">
                    <div style="background:#f97316; padding:22px 28px; text-align:center;">
                      <div style="color:#fff; font-size:13px; letter-spacing:2px;">LA SOLUCIÓN</div>
                      <div style="color:#fff; font-size:22px; font-weight:bold;">Ferretera</div>
                    </div>
                    <div style="padding:32px 28px; color:#1f2937;">
                      <p style="margin:0 0 8px;">Hola <strong>%s</strong>,</p>
                      <p style="margin:0 0 20px; color:#4b5563;">Usa este código para completar tu inicio de sesión en dos pasos.</p>
                      <div style="background:#fff7ed; border:1px dashed #f97316; border-radius:10px; text-align:center; padding:18px;">
                        <div style="font-size:12px; color:#9a3412; letter-spacing:1px;">CÓDIGO DE ACCESO</div>
                        <div style="font-size:34px; font-weight:bold; letter-spacing:8px; color:#f97316; margin-top:6px;">%s</div>
                      </div>
                      <p style="margin:20px 0 0; font-size:14px; color:#4b5563;">Vence en <strong>3 minutos</strong>. Si no intentaste iniciar sesión, avisa de inmediato.</p>
                    </div>
                    <div style="background:#fafafa; padding:14px 28px; text-align:center; font-size:12px; color:#9ca3af;">
                      La Solución Ferretera · Km. 08 Carretera Piura – Chulucanas
                    </div>
                  </div>
                </div>
                """.formatted(nombres == null || nombres.isBlank() ? "" : HtmlUtils.htmlEscape(nombres), codigo);
    }

    private static String htmlCodigo(String nombres, String codigo) {
        return """
                <div style="background:#f4f4f5; padding:32px 12px; font-family:Arial, sans-serif;">
                  <div style="max-width:460px; margin:auto; background:#ffffff; border-radius:12px; overflow:hidden; box-shadow:0 2px 8px rgba(0,0,0,.06);">
                    <div style="background:#f97316; padding:22px 28px; text-align:center;">
                      <div style="color:#fff; font-size:13px; letter-spacing:2px;">LA SOLUCIÓN</div>
                      <div style="color:#fff; font-size:22px; font-weight:bold;">Ferretera</div>
                    </div>
                    <div style="padding:32px 28px; color:#1f2937;">
                      <p style="margin:0 0 8px;">Hola <strong>%s</strong>,</p>
                      <p style="margin:0 0 20px; color:#4b5563;">Usa este código para crear tu nueva clave. Nadie de la ferretería te lo pedirá.</p>
                      <div style="background:#fff7ed; border:1px dashed #f97316; border-radius:10px; text-align:center; padding:18px;">
                        <div style="font-size:12px; color:#9a3412; letter-spacing:1px;">TU CÓDIGO</div>
                        <div style="font-size:34px; font-weight:bold; letter-spacing:8px; color:#f97316; margin-top:6px;">%s</div>
                      </div>
                      <p style="margin:20px 0 0; font-size:14px; color:#4b5563;">Vence en <strong>3 minutos</strong>. Si no pediste este cambio, ignora el mensaje.</p>
                    </div>
                    <div style="background:#fafafa; padding:14px 28px; text-align:center; font-size:12px; color:#9ca3af;">
                      La Solución Ferretera · Km. 08 Carretera Piura – Chulucanas
                    </div>
                  </div>
                </div>
                """.formatted(nombres == null ? "" : HtmlUtils.htmlEscape(nombres), codigo);
    }

    private static class CodigoRecuperacion {
        final String codigo;
        final Integer idUsuario;
        final LocalDateTime creado = LocalDateTime.now();
        final LocalDateTime vence = creado.plusMinutes(MINUTOS_VIGENCIA);
        final AtomicInteger fallos = new AtomicInteger();

        CodigoRecuperacion(String codigo, Integer idUsuario) {
            this.codigo = codigo;
            this.idUsuario = idUsuario;
        }
    }

    private static class Desafio2FA {
        final Integer idUsuario;
        final String cuenta;
        final String email;
        final String codigo;
        final LocalDateTime ultimoEnvio;
        final LocalDateTime vence;
        final AtomicInteger fallos;

        Desafio2FA(Integer idUsuario, String cuenta, String email, String codigo) {
            this(idUsuario, cuenta, email, codigo, LocalDateTime.now(), new AtomicInteger());
        }

        private Desafio2FA(Integer idUsuario, String cuenta, String email, String codigo,
                           LocalDateTime ultimoEnvio, AtomicInteger fallos) {
            this.idUsuario = idUsuario;
            this.cuenta = cuenta;
            this.email = email;
            this.codigo = codigo;
            this.ultimoEnvio = ultimoEnvio;
            this.vence = ultimoEnvio.plusMinutes(MINUTOS_VIGENCIA);
            this.fallos = fallos;
        }

        Desafio2FA conNuevoCodigo(String nuevoCodigo) {
            return new Desafio2FA(idUsuario, cuenta, email, nuevoCodigo, LocalDateTime.now(), new AtomicInteger());
        }
    }

    @PostMapping("/activar")
    public ResponseEntity<String> activar(@RequestBody Map<String, String> datos) {
        String token = datos.get("token");
        String clave = datos.get("clave");
        Usuario u = usuarioRepository.findByTokenActivacion(token).orElse(null);
        if (u == null || u.getFecToken() == null || u.getFecToken().isBefore(LocalDateTime.now())) {
            return ResponseEntity.badRequest().body("Enlace inválido o vencido.");
        }
        u.setHashClave(passwordEncoder.encode(clave));
        u.setEstado("ACTIVO");
        u.setTokenActivacion(null);
        u.setFecToken(null);
        usuarioRepository.save(u);
        return ResponseEntity.ok("Cuenta activada.");
    }
}
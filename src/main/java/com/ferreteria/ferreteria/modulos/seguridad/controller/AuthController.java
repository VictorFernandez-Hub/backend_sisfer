package com.ferreteria.ferreteria.modulos.seguridad.controller;

import com.ferreteria.ferreteria.modulos.seguridad.dto.AuthResponseDTO;
import com.ferreteria.ferreteria.modulos.seguridad.dto.LoginRequestDTO;
import com.ferreteria.ferreteria.modulos.seguridad.repository.BitacoraRepository;
import com.ferreteria.ferreteria.modulos.seguridad.service.BitacoraService;
import com.ferreteria.ferreteria.modulos.seguridad.service.CorreoService;
import com.ferreteria.ferreteria.modulos.seguridad.service.UserDetailsServiceImpl;
import com.ferreteria.ferreteria.modulos.usuario.model.Usuario;
import com.ferreteria.ferreteria.modulos.usuario.repository.UsuarioRepository;
import com.ferreteria.ferreteria.modulos.usuario.service.UsuarioService;
import com.ferreteria.ferreteria.modulos.usuario.service.UsuarioService.InfoActivacionResponse;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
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
    private final UsuarioService usuarioService;

    @Value("${app.2fa.device-secret:sisfer-2fa-device-secret-key-2026}")
    private String deviceSecret;

    @Value("${server.servlet.session.cookie.secure:false}")
    private boolean cookieSecure;

    @Value("${server.servlet.session.cookie.same-site:lax}")
    private String cookieSameSite;

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ZoneId ZONA_PERU = ZoneId.of("America/Lima");

    private final Map<String, CodigoRecuperacion> codigos = new ConcurrentHashMap<>();

    public static final String CIERRE_REGISTRADO = "BITACORA_CIERRE_REGISTRADO";
    private static final String SESION_2FA_PENDIENTE = "SISFER_PENDING_2FA";
    private static final String COOKIE_DISPOSITIVO_2FA = "SISFER_TRUSTED_2FA";
    private static final String ROL_ADMIN_SISTEMA = "ADMIN_SISTEMA";

    private static final int MINUTOS_VIGENCIA = 3;
    private static final int SEGUNDOS_ESPERA_REENVIO = 60;
    private static final int MAX_INTENTOS_CODIGO = 5;
    private static final int MINUTOS_BLOQUEO_ADMIN = 15;

    public AuthController(AuthenticationManager authenticationManager,
            UsuarioRepository usuarioRepository,
            PasswordEncoder passwordEncoder,
            BitacoraRepository bitacoraRepository,
            CorreoService correoService,
            BitacoraService bitacora,
            UserDetailsServiceImpl userDetailsService,
            UsuarioService usuarioService) {
        this.bitacora = bitacora;
        this.authenticationManager = authenticationManager;
        this.usuarioRepository = usuarioRepository;
        this.passwordEncoder = passwordEncoder;
        this.bitacoraRepository = bitacoraRepository;
        this.correoService = correoService;
        this.userDetailsService = userDetailsService;
        this.usuarioService = usuarioService;
    }

    // ===================== ACTIVACIÓN DE CUENTA =====================

    @GetMapping("/activar/info")
    public ResponseEntity<InfoActivacionResponse> infoActivacion(@RequestParam("token") String token) {
        return ResponseEntity.ok(usuarioService.obtenerInfoActivacion(token));
    }

    @PostMapping("/activar")
    public ResponseEntity<?> activar(@RequestBody Map<String, String> payload) {
        String token = payload != null ? payload.get("token") : null;
        String clave = payload != null ? payload.get("clave") : null;

        usuarioService.activarCuenta(token, clave);

        return ResponseEntity.ok(
                Map.of("mensaje", "Cuenta activada correctamente.")
        );
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody LoginRequestDTO loginRequest,
            HttpServletRequest request,
            HttpServletResponse response) {
        String cuenta = loginRequest.getCuenta() == null ? "" : loginRequest.getCuenta().trim();
        if (cuenta.contains("@")) {
            return ResponseEntity.badRequest().body("Solo se permite nombre de usuario, no correo electrónico.");
        }

        try {
            Usuario porVencer = usuarioRepository.findByCuenta(cuenta).orElse(null);
            LocalDate hoyPeru = LocalDate.now(ZONA_PERU);
            if (porVencer != null
                    && "PLAZO_FIJO".equalsIgnoreCase(porVencer.getTipoContrato())
                    && porVencer.getFecFin() != null
                    && porVencer.getFecFin().isBefore(hoyPeru)) {
                if ("ACTIVO".equalsIgnoreCase(porVencer.getEstado())) {
                    porVencer.setEstado("INACTIVO");
                    usuarioRepository.save(porVencer);
                }
                bitacora.registrarUsuario(porVencer.getIdUsuario(), "SEGURIDAD", "LOGIN_RECHAZADO",
                        "Intentó ingresar con el contrato vencido (" + porVencer.getFecFin()
                                + "). La cuenta quedó INACTIVA",
                        false);
                return ResponseEntity.status(403).body(
                        Map.of("mensaje",
                                "Su contrato ha expirado y su cuenta quedó inactiva. Comuníquese con el administrador del negocio para renovarlo."));
            }

            Authentication authentication = authenticationManager.authenticate(
                    new UsernamePasswordAuthenticationToken(cuenta, loginRequest.getClave()));

            Usuario ingresado = usuarioRepository.findByCuenta(cuenta).orElse(null);
            if (ingresado == null) {
                return ResponseEntity.status(401).body("Usuario o contraseña incorrectos.");
            }

            return iniciarFlujoPostAutenticacion(ingresado, authentication, request, response);

        } catch (org.springframework.security.authentication.LockedException e) {
            Usuario bloqueado = usuarioRepository.findByCuenta(cuenta).orElse(null);
            if (bloqueado != null && esAdminSistema(bloqueado)) {
                LocalDateTime ahoraPeru = LocalDateTime.now(ZONA_PERU);
                LocalDateTime inicioBloqueo = bloqueado.getFecModifica();
                LocalDateTime finBloqueo = inicioBloqueo != null
                        ? inicioBloqueo.plusMinutes(MINUTOS_BLOQUEO_ADMIN)
                        : ahoraPeru;

                if (ahoraPeru.isAfter(finBloqueo) || ahoraPeru.isEqual(finBloqueo)) {
                    bloqueado.setEstado("ACTIVO");
                    bloqueado.setNumIntentos((short) 0);
                    bloqueado.setFecModifica(ahoraPeru);
                    usuarioRepository.save(bloqueado);
                    bitacora.registrarUsuario(bloqueado.getIdUsuario(), "SEGURIDAD", "DESBLOQUEO_TEMPORAL",
                            "Bloqueo temporal de " + MINUTOS_BLOQUEO_ADMIN + " minutos cumplido para ADMIN_SISTEMA",
                            true);

                    try {
                        Authentication authReintento = authenticationManager.authenticate(
                                new UsernamePasswordAuthenticationToken(cuenta, loginRequest.getClave()));
                        Usuario reactivado = usuarioRepository.findByCuenta(cuenta).orElse(bloqueado);
                        return iniciarFlujoPostAutenticacion(reactivado, authReintento, request, response);
                    } catch (org.springframework.security.core.AuthenticationException authEx) {
                        return manejarFalloAutenticacion(cuenta, authEx);
                    }
                }

                long segundosRestantes = Math.max(1, Duration.between(ahoraPeru, finBloqueo).getSeconds());
                long minutosRestantes = (segundosRestantes + 59) / 60;
                registrarRechazo(cuenta,
                        "Intentó ingresar con la cuenta ADMIN_SISTEMA bloqueada temporalmente ("
                                + minutosRestantes + " min restantes)");
                return ResponseEntity.status(403).body(
                        "Usuario bloqueado por intentos fallidos. Intente nuevamente en "
                                + minutosRestantes + (minutosRestantes == 1 ? " minuto." : " minutos."));
            }

            registrarRechazo(cuenta, "Intentó ingresar con la cuenta BLOQUEADA");
            return ResponseEntity.status(403).body(
                    "Usuario bloqueado. Comunícate con el área de sistemas para la revisión.");
        } catch (org.springframework.security.authentication.DisabledException e) {
            registrarRechazo(cuenta, "Intentó ingresar con la cuenta INACTIVA");
            return ResponseEntity.status(403).body(
                    "Usuario inactivo. Comunícate con el administrador del negocio.");
        } catch (org.springframework.security.core.AuthenticationException e) {
            return manejarFalloAutenticacion(cuenta, e);
        }
    }

    private ResponseEntity<?> iniciarFlujoPostAutenticacion(Usuario ingresado,
            Authentication authentication,
            HttpServletRequest request,
            HttpServletResponse response) {
        String correo = normalizar(ingresado.getEmail());
        if (correo.isEmpty() || !correo.contains("@")) {
            return ResponseEntity.status(403).body(
                    "Su cuenta no tiene un correo electrónico registrado para la verificación en dos pasos. Comuníquese con el administrador.");
        }

        HttpSession session = request.getSession(true);

        if (dispositivoConfiableValido(request, ingresado.getIdUsuario())) {
            return completarInicioSesion(ingresado, authentication, request, response);
        }

        Desafio2FA desafio = (Desafio2FA) session.getAttribute(SESION_2FA_PENDIENTE);
        if (desafio != null && desafio.idUsuario.equals(ingresado.getIdUsuario())
                && desafio.ultimoEnvio.plusSeconds(SEGUNDOS_ESPERA_REENVIO).isAfter(LocalDateTime.now())) {
            long faltan = Duration.between(LocalDateTime.now(),
                    desafio.ultimoEnvio.plusSeconds(SEGUNDOS_ESPERA_REENVIO)).getSeconds() + 1;
            return ResponseEntity.status(429).body(
                    "Ya se envió un código recientemente. Espere " + faltan + " segundos para solicitar otro.");
        }

        String codigo = String.format("%06d", RANDOM.nextInt(1_000_000));
        Desafio2FA nuevoDesafio = new Desafio2FA(ingresado.getIdUsuario(), ingresado.getCuenta(), correo, codigo);

        try {
            correoService.enviar(
                    ingresado.getEmail(),
                    "Código de verificación en dos pasos - La Solución Ferretera",
                    htmlCodigo2fa(ingresado.getNombres(), codigo));
        } catch (Exception e) {
            log.error("No se pudo enviar el código 2FA a {}: {}", CorreoService.ocultar(correo), e.getMessage(), e);
            return ResponseEntity.status(502).body(
                    "No se pudo enviar el código de verificación al correo en este momento. Intente nuevamente.");
        }

        session.setAttribute(SESION_2FA_PENDIENTE, nuevoDesafio);

        AuthResponseDTO dto = new AuthResponseDTO(
                ingresado.getCuenta(),
                "Se envió un código de verificación a tu correo.",
                List.of(),
                true,
                CorreoService.ocultar(correo));
        return ResponseEntity.ok(dto);
    }

    private ResponseEntity<?> manejarFalloAutenticacion(String cuenta,
            org.springframework.security.core.AuthenticationException e) {
        Usuario fallido = usuarioRepository.findByCuenta(cuenta).orElse(null);
        if (fallido != null && "ACTIVO".equalsIgnoreCase(fallido.getEstado())) {
            int intentos = (fallido.getNumIntentos() == null ? 0 : fallido.getNumIntentos()) + 1;
            fallido.setNumIntentos((short) intentos);
            if (intentos >= 3) {
                fallido.setEstado("BLOQUEADO");
                fallido.setFecModifica(LocalDateTime.now(ZONA_PERU));
                usuarioRepository.save(fallido);
                if (esAdminSistema(fallido)) {
                    bitacora.registrarUsuario(fallido.getIdUsuario(), "SEGURIDAD", "BLOQUEO_TEMPORAL",
                            "Cuenta ADMIN_SISTEMA bloqueada por " + MINUTOS_BLOQUEO_ADMIN
                                    + " minutos tras 3 intentos fallidos de contraseña",
                            false);
                    return ResponseEntity.status(403).body(
                            "Usuario bloqueado por intentos fallidos durante " + MINUTOS_BLOQUEO_ADMIN + " minutos.");
                }
                bitacora.registrarUsuario(fallido.getIdUsuario(), "SEGURIDAD", "BLOQUEO",
                        "Cuenta bloqueada por 3 intentos fallidos de contraseña", false);
                return ResponseEntity.status(403).body(
                        "Usuario bloqueado por intentos fallidos. Comunícate con el área de sistemas.");
            }
            usuarioRepository.save(fallido);
            bitacora.registrarUsuario(fallido.getIdUsuario(), "SEGURIDAD", "LOGIN_FALLIDO",
                    "Contraseña incorrecta. Intento " + intentos + " de 3", false);
            return ResponseEntity.status(401).body(
                    "Contraseña incorrecta. Intento " + intentos + " de 3.");
        }
        return ResponseEntity.status(401).body("Usuario o contraseña incorrectos.");
    }

    private boolean esAdminSistema(Usuario usuario) {
        return usuario != null
                && usuario.getRol() != null
                && ROL_ADMIN_SISTEMA.equalsIgnoreCase(usuario.getRol().getCodigo());
    }

    @PostMapping("/verificar-2fa")
    public ResponseEntity<?> verificar2fa(@RequestBody Map<String, Object> body,
            HttpServletRequest request,
            HttpServletResponse response) {
        HttpSession session = request.getSession(false);
        Desafio2FA desafio = session != null ? (Desafio2FA) session.getAttribute(SESION_2FA_PENDIENTE) : null;

        if (desafio == null) {
            return ResponseEntity.badRequest()
                    .body("No hay una verificación en dos pasos activa. Inicie sesión nuevamente.");
        }

        if (LocalDateTime.now().isAfter(desafio.vence)) {
            session.removeAttribute(SESION_2FA_PENDIENTE);
            return ResponseEntity.badRequest()
                    .body("El código venció. Inicie sesión nuevamente para solicitar uno nuevo.");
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
                    "Código incorrecto. Le quedan " + (MAX_INTENTOS_CODIGO - fallos) + " intentos.");
        }

        Usuario usuario = usuarioRepository.findById(desafio.idUsuario).orElse(null);
        if (usuario == null || !"ACTIVO".equalsIgnoreCase(usuario.getEstado())) {
            session.removeAttribute(SESION_2FA_PENDIENTE);
            return ResponseEntity.status(403).body("La cuenta no está disponible para iniciar sesión.");
        }

        session.removeAttribute(SESION_2FA_PENDIENTE);

        UserDetails userDetails = userDetailsService.loadUserByUsername(usuario.getCuenta());
        Authentication authentication = new UsernamePasswordAuthenticationToken(
                userDetails, null, userDetails.getAuthorities());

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
                    htmlCodigo2fa(actualizado.cuenta, nuevoCodigo));
        } catch (Exception e) {
            log.error("Error al reenviar código 2FA a {}: {}", CorreoService.ocultar(actualizado.email), e.getMessage(),
                    e);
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
                null));
    }

    private boolean dispositivoConfiableValido(HttpServletRequest request, Integer idUsuario) {
        if (idUsuario == null || request.getCookies() == null)
            return false;
        ZonedDateTime ahora = ZonedDateTime.now(ZONA_PERU);
        if (ahora.getDayOfWeek() == DayOfWeek.SUNDAY)
            return false;

        for (Cookie cookie : request.getCookies()) {
            if (COOKIE_DISPOSITIVO_2FA.equals(cookie.getName())) {
                String valor = cookie.getValue();
                if (valor == null || !valor.contains("."))
                    return false;
                String[] partes = valor.split("\\.", 2);
                String payload = partes[0];
                String firma = partes[1];
                if (!firmarHmac(payload).equals(firma))
                    return false;

                try {
                    String decoded = new String(Base64.getUrlDecoder().decode(payload), StandardCharsets.UTF_8);
                    String[] campos = decoded.split(":");
                    if (campos.length != 2)
                        return false;
                    Integer idCookie = Integer.parseInt(campos[0]);
                    long expEpochSecond = Long.parseLong(campos[1]);
                    return idUsuario.equals(idCookie) && ahora.toEpochSecond() < expEpochSecond;
                } catch (Exception ex) {
                    return false;
                }
            }
        }
        return false;
    }

    private void agregarCookieDispositivoConfiable(HttpServletResponse response, Integer idUsuario) {
        ZonedDateTime ahora = ZonedDateTime.now(ZONA_PERU);
        ZonedDateTime finSabado = ahora
                .with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY))
                .withHour(23)
                .withMinute(59)
                .withSecond(59)
                .withNano(0);

        long expEpochSecond = finSabado.toEpochSecond();
        int maxAgeSegundos = (int) Math.max(60, Duration.between(ahora, finSabado).getSeconds());

        String raw = idUsuario + ":" + expEpochSecond;
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        String firma = firmarHmac(payload);
        String cookieValue = payload + "." + firma;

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
            usuarioRepository.findByCuenta(actual.getName()).ifPresent(
                    u -> bitacora.registrarUsuario(u.getIdUsuario(), "SEGURIDAD", "LOGOUT", "Cerró sesión", true));
        }
        if (session != null) {
            session.setAttribute(CIERRE_REGISTRADO, Boolean.TRUE);
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        return ResponseEntity.ok("Sesión cerrada exitosamente");
    }

    // ===================== VALIDAR CUENTA, RECORDAR CORREO Y RECUPERACIÓN =====================

    @GetMapping("/validar-cuenta")
    public ResponseEntity<?> validarCuenta(@RequestParam String cuenta) {
        String valor = texto(cuenta);
        if (valor.isEmpty()) {
            return ResponseEntity.badRequest()
                    .body(Map.of("mensaje", "Debes ingresar un usuario."));
        }

        if (valor.contains("@")) {
            return ResponseEntity.badRequest()
                    .body(Map.of("mensaje", "Solo se permite nombre de usuario, no correo electrónico."));
        }

        List<Usuario> encontrados = usuarioRepository.findAllByCuentaIgnoreCase(valor);
        if (encontrados.isEmpty()) {
            return ResponseEntity.status(404)
                    .body(Map.of("mensaje", "El usuario ingresado no existe."));
        }

        if (encontrados.size() > 1) {
            return ResponseEntity.status(409)
                    .body(Map.of("mensaje",
                            "Existen varias cuentas con ese nombre. Comuníquese con el área de sistemas."));
        }

        Usuario usuario = encontrados.get(0);
        LocalDate hoyPeru = LocalDate.now(ZONA_PERU);
        if ("PLAZO_FIJO".equalsIgnoreCase(usuario.getTipoContrato())
                && usuario.getFecFin() != null
                && usuario.getFecFin().isBefore(hoyPeru)) {
            return ResponseEntity.status(403)
                    .body(Map.of("mensaje", "Su contrato ha expirado. Comuníquese con el administrador del negocio."));
        }

        String correo = normalizar(usuario.getEmail());
        String correoEnmascarado = (!correo.isEmpty() && correo.contains("@"))
                ? CorreoService.ocultar(correo)
                : "";

        return ResponseEntity.ok(Map.of(
                "cuenta", usuario.getCuenta(),
                "correoEnmascarado", correoEnmascarado));
    }

    @GetMapping("/recordar-correo")
    public ResponseEntity<?> recordarCorreo(@RequestParam String identificador) {
        String valor = texto(identificador);
        if (valor.isEmpty()) {
            return ResponseEntity.badRequest()
                    .body(Map.of("mensaje", "Debes ingresar un usuario o correo."));
        }

        List<Usuario> encontrados = usuarioRepository.findAllByCuentaIgnoreCaseOrEmailIgnoreCase(valor, valor);
        if (encontrados.isEmpty()) {
            return ResponseEntity.status(404)
                    .body(Map.of("mensaje", "El usuario o correo ingresado no existe."));
        }

        if (encontrados.size() > 1) {
            return ResponseEntity.status(409)
                    .body(Map.of("mensaje", "Existen varias cuentas asociadas. Comuníquese con el área de sistemas."));
        }

        Usuario usuario = encontrados.get(0);
        String estadoActual = usuario.getEstado() == null ? "" : usuario.getEstado().trim().toUpperCase();
        if ("BLOQUEADO".equals(estadoActual)) {
            return ResponseEntity.status(423)
                    .body(Map.of("mensaje",
                            "Su cuenta está bloqueada. Debe ser activada o rehabilitada antes de solicitar un código de recuperación."));
        }
        if (!"ACTIVO".equals(estadoActual)) {
            return ResponseEntity.status(403)
                    .body(Map.of("mensaje",
                            "La cuenta está inactiva y debe ser activada antes de solicitar un código de recuperación."));
        }

        String correo = normalizar(usuario.getEmail());
        if (correo.isEmpty() || !correo.contains("@")) {
            return ResponseEntity.status(404)
                    .body(Map.of("mensaje", "El usuario no tiene un correo registrado."));
        }

        return ResponseEntity.ok(Map.of("correoEnmascarado", CorreoService.ocultar(correo)));
    }

    @PostMapping("/solicitar-codigo")
    public ResponseEntity<?> solicitarCodigo(@RequestBody Map<String, String> body) {
        String identificador = texto(body.get("email"));
        if (identificador.isEmpty()) {
            return ResponseEntity.badRequest()
                    .body(Map.of("mensaje", "Ingrese un usuario o correo válido."));
        }

        String normal = normalizar(identificador);
        List<Usuario> usuarios = identificador.contains("@")
                ? usuarioRepository.findAllByEmailIgnoreCase(normal)
                : usuarioRepository.findAllByCuentaIgnoreCaseOrEmailIgnoreCase(identificador, normal);

        if (usuarios.isEmpty()) {
            return ResponseEntity.status(404)
                    .body(Map.of("mensaje", "El usuario o correo no existe."));
        }

        if (usuarios.size() > 1) {
            log.warn("Recuperación rechazada: {} cuentas comparten el identificador {}",
                    usuarios.size(), CorreoService.ocultar(identificador));
            return ResponseEntity.status(409)
                    .body(Map.of("mensaje",
                            "Este identificador está asociado a varias cuentas. Comuníquese con el área de sistemas."));
        }

        Usuario usuario = usuarios.get(0);
        String estadoActual = usuario.getEstado() == null ? "" : usuario.getEstado().trim().toUpperCase();

        if ("BLOQUEADO".equals(estadoActual)) {
            return ResponseEntity.status(423)
                    .body(Map.of("mensaje",
                            "Su cuenta está bloqueada. Debe ser activada o rehabilitada antes de solicitar un código de recuperación."));
        }

        if (!"ACTIVO".equals(estadoActual)) {
            return ResponseEntity.status(403)
                    .body(Map.of("mensaje",
                            "La cuenta está inactiva y debe ser activada antes de solicitar un código de recuperación."));
        }

        LocalDate hoyPeru = LocalDate.now(ZONA_PERU);
        if ("PLAZO_FIJO".equalsIgnoreCase(usuario.getTipoContrato())
                && usuario.getFecFin() != null
                && usuario.getFecFin().isBefore(hoyPeru)) {
            usuario.setEstado("INACTIVO");
            usuarioRepository.save(usuario);
            return ResponseEntity.status(403)
                    .body(Map.of("mensaje",
                            "Su contrato ha expirado y la cuenta está inactiva. Comuníquese con el administrador del negocio."));
        }

        String email = normalizar(usuario.getEmail());
        if (email.isEmpty() || !email.contains("@")) {
            return ResponseEntity.status(400)
                    .body(Map.of("mensaje", "La cuenta no tiene un correo válido registrado."));
        }

        CodigoRecuperacion previo = codigos.get(email);
        if (previo != null && previo.creado.plusSeconds(SEGUNDOS_ESPERA_REENVIO).isAfter(LocalDateTime.now())) {
            long faltan = Duration.between(LocalDateTime.now(),
                    previo.creado.plusSeconds(SEGUNDOS_ESPERA_REENVIO)).getSeconds() + 1;
            return ResponseEntity.status(429)
                    .body(Map.of("mensaje", "Espere " + faltan + " segundos para pedir otro código."));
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
            log.error("No se pudo enviar el código de recuperación a {}: {}",
                    CorreoService.ocultar(email), e.getMessage(), e);
            return ResponseEntity.status(502)
                    .body(Map.of("mensaje",
                            "No se pudo enviar el correo en este momento. Intente nuevamente en unos minutos."));
        }

        bitacora.registrarUsuario(usuario.getIdUsuario(), "SEGURIDAD", "SOLICITAR_CODIGO",
                "Pidió un código para recuperar la clave", true);

        return ResponseEntity.ok(Map.of(
                "mensaje", "Código enviado.",
                "correoEnmascarado", CorreoService.ocultar(email)));
    }

    @PostMapping("/validar-codigo")
    public ResponseEntity<String> validarCodigo(@RequestBody Map<String, String> body) {
        String email = resolverCorreoClave(texto(body.get("email")));
        String error = verificarCodigo(email, texto(body.get("codigo")));
        return error == null ? ResponseEntity.ok("Código correcto.") : ResponseEntity.badRequest().body(error);
    }

    @PostMapping("/cambiar-clave")
    public ResponseEntity<String> cambiarClave(@RequestBody Map<String, String> body) {
        String email = resolverCorreoClave(texto(body.get("email")));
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

    private String resolverCorreoClave(String identificador) {
        if (identificador.isEmpty())
            return "";
        String normal = normalizar(identificador);
        if (codigos.containsKey(normal))
            return normal;

        List<Usuario> encontrados = usuarioRepository.findAllByCuentaIgnoreCaseOrEmailIgnoreCase(
                identificador, normal);
        if (!encontrados.isEmpty()) {
            return normalizar(encontrados.get(0).getEmail());
        }
        return normal;
    }

    private void registrarRechazo(String cuenta, String detalle) {
        if (cuenta == null || cuenta.isEmpty())
            return;
        usuarioRepository.findByCuenta(cuenta).ifPresent(
                u -> bitacora.registrarUsuario(u.getIdUsuario(), "SEGURIDAD", "LOGIN_RECHAZADO", detalle, false));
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
        String nombreSeguro = (nombres == null || nombres.isBlank()) ? "Usuario" : nombres.trim();
        return """
                <div style="background:#f4f4f5; padding:32px 12px; font-family:Arial, sans-serif;">
                  <div style="max-width:460px; margin:auto; background:#ffffff; border-radius:12px; overflow:hidden; box-shadow:0 2px 8px rgba(0,0,0,.06);">
                    <div style="background:#f97316; padding:22px 28px; text-align:center;">
                      <h2 style="margin:0; color:#ffffff; font-size:20px;">La Solución Ferretera</h2>
                    </div>
                    <div style="padding:28px; color:#1f2937; font-size:14px; line-height:1.6;">
                      <p style="margin-top:0;">Hola <strong>%s</strong>,</p>
                      <p>Tu código de verificación en dos pasos es:</p>
                      <div style="text-align:center; margin:24px 0;">
                        <span style="display:inline-block; background:#fff7ed; border:1px solid #fdba74; color:#c2410c; font-size:28px; font-weight:bold; letter-spacing:6px; padding:12px 24px; border-radius:8px;">%s</span>
                      </div>
                      <p style="margin-bottom:0; color:#6b7280; font-size:12px;">Este código vence en %d minutos. Si no solicitaste este ingreso, comunícate con el administrador.</p>
                    </div>
                  </div>
                </div>
                """.formatted(nombreSeguro, codigo, MINUTOS_VIGENCIA);
    }

    private static String htmlCodigo(String nombres, String codigo) {
        String nombreSeguro = (nombres == null || nombres.isBlank()) ? "Usuario" : nombres.trim();
        return """
                <div style="background:#f4f4f5; padding:32px 12px; font-family:Arial, sans-serif;">
                  <div style="max-width:460px; margin:auto; background:#ffffff; border-radius:12px; overflow:hidden; box-shadow:0 2px 8px rgba(0,0,0,.06);">
                    <div style="background:#1a1a1a; padding:22px 28px; text-align:center;">
                      <h2 style="margin:0; color:#f97316; font-size:20px;">La Solución Ferretera</h2>
                    </div>
                    <div style="padding:28px; color:#1f2937; font-size:14px; line-height:1.6;">
                      <p style="margin-top:0;">Hola <strong>%s</strong>,</p>
                      <p>Utiliza el siguiente código para recuperar tu contraseña:</p>
                      <div style="text-align:center; margin:24px 0;">
                        <span style="display:inline-block; background:#f4f4f5; border:1px solid #d4d4d8; color:#111827; font-size:28px; font-weight:bold; letter-spacing:6px; padding:12px 24px; border-radius:8px;">%s</span>
                      </div>
                      <p style="margin-bottom:0; color:#6b7280; font-size:12px;">Este código vence en %d minutos. Si no solicitaste este cambio, ignora este mensaje.</p>
                    </div>
                  </div>
                </div>
                """.formatted(nombreSeguro, codigo, MINUTOS_VIGENCIA);
    }

    private static class Desafio2FA {
        final Integer idUsuario;
        final String cuenta;
        final String email;
        final String codigo;
        final LocalDateTime ultimoEnvio;
        final LocalDateTime vence;
        final AtomicInteger fallos = new AtomicInteger(0);

        Desafio2FA(Integer idUsuario, String cuenta, String email, String codigo) {
            this.idUsuario = idUsuario;
            this.cuenta = cuenta;
            this.email = email;
            this.codigo = codigo;
            this.ultimoEnvio = LocalDateTime.now();
            this.vence = this.ultimoEnvio.plusMinutes(MINUTOS_VIGENCIA);
        }

        Desafio2FA conNuevoCodigo(String nuevoCodigo) {
            return new Desafio2FA(this.idUsuario, this.cuenta, this.email, nuevoCodigo);
        }
    }

    private static class CodigoRecuperacion {
        final String codigo;
        final Integer idUsuario;
        final LocalDateTime creado;
        final LocalDateTime vence;
        final AtomicInteger fallos = new AtomicInteger(0);

        CodigoRecuperacion(String codigo, Integer idUsuario) {
            this.codigo = codigo;
            this.idUsuario = idUsuario;
            this.creado = LocalDateTime.now();
            this.vence = this.creado.plusMinutes(MINUTOS_VIGENCIA);
        }
    }
}
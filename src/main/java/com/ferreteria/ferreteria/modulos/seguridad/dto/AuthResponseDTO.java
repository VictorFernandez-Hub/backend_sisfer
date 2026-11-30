package com.ferreteria.ferreteria.modulos.seguridad.dto;

import java.util.List;

public class AuthResponseDTO {

    private String cuenta;
    private String mensaje;
    private List<String> roles;
    private boolean requiere2fa;
    private String correoEnmascarado;

    public AuthResponseDTO() {}

    public AuthResponseDTO(String cuenta, String mensaje, List<String> roles) {
        this.cuenta = cuenta;
        this.mensaje = mensaje;
        this.roles = roles;
        this.requiere2fa = false;
    }

    public AuthResponseDTO(String cuenta, String mensaje, List<String> roles, boolean requiere2fa, String correoEnmascarado) {
        this.cuenta = cuenta;
        this.mensaje = mensaje;
        this.roles = roles;
        this.requiere2fa = requiere2fa;
        this.correoEnmascarado = correoEnmascarado;
    }

    public String getCuenta() { return cuenta; }
    public void setCuenta(String cuenta) { this.cuenta = cuenta; }

    public String getMensaje() { return mensaje; }
    public void setMensaje(String mensaje) { this.mensaje = mensaje; }

    public List<String> getRoles() { return roles; }
    public void setRoles(List<String> roles) { this.roles = roles; }

    public boolean isRequiere2fa() { return requiere2fa; }
    public void setRequiere2fa(boolean requiere2fa) { this.requiere2fa = requiere2fa; }

    public String getCorreoEnmascarado() { return correoEnmascarado; }
    public void setCorreoEnmascarado(String correoEnmascarado) { this.correoEnmascarado = correoEnmascarado; }
}
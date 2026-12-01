package com.ferreteria.ferreteria.modulos.usuario.repository;

import com.ferreteria.ferreteria.modulos.usuario.model.Usuario;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface UsuarioRepository extends JpaRepository<Usuario, Integer> {

    Optional<Usuario> findByCuenta(String cuenta);

    Optional<Usuario> findByDni(String dni);

    Optional<Usuario> findByTokenActivacion(String tokenActivacion);

    List<Usuario> findAllByCuentaIgnoreCase(String cuenta);

    List<Usuario> findAllByCuentaIgnoreCaseOrEmailIgnoreCase(String cuenta, String email);

    List<Usuario> findAllByEmailIgnoreCase(String email);
}
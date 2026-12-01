-- El vendedor no administra productos. Los busca dentro de la venta.
DELETE rm
FROM rol_modulo rm
JOIN rol r ON r.id_rol = rm.id_rol
WHERE r.codigo = 'VENDEDOR'
  AND rm.modulo = 'PRODUCTOS';

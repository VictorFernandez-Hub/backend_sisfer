-- Cada módulo puede ser solo lectura o también edición.
-- Lo ya guardado sigue pudiendo editar, para no quitarle el trabajo a almacén, vendedor ni administrador del negocio.
ALTER TABLE rol_modulo
  ADD COLUMN puede_editar TINYINT(1) NOT NULL DEFAULT 1 COMMENT '1 edita la pantalla, 0 solo la consulta';

UPDATE rol_modulo rm
JOIN rol r ON r.id_rol = rm.id_rol
SET rm.puede_editar = 0
WHERE r.codigo IN ('GERENTE', 'ADMIN_SISTEMA');

UPDATE rol_modulo rm
JOIN rol r ON r.id_rol = rm.id_rol
SET rm.puede_editar = 1
WHERE r.codigo = 'ADMIN_SISTEMA'
  AND rm.modulo IN ('USUARIOS', 'ROLES', 'BITACORA');

UPDATE rol SET descripcion = 'Usuarios, roles y bitácora. La tienda la consulta y no la modifica.'
WHERE codigo = 'ADMIN_SISTEMA';

UPDATE rol SET descripcion = 'Consulta clientes, productos, compras, ventas, inventario, kardex y reportes. No registra.'
WHERE codigo = 'GERENTE';

INSERT IGNORE INTO rol_modulo (id_rol, modulo, puede_editar)
SELECT r.id_rol, m.modulo, 0
FROM rol r
JOIN (
  SELECT 'VENTAS' AS modulo UNION ALL
  SELECT 'COMPRAS' UNION ALL
  SELECT 'REPORTES' UNION ALL
  SELECT 'CLIENTES' UNION ALL
  SELECT 'PRODUCTOS' UNION ALL
  SELECT 'PROVEEDORES' UNION ALL
  SELECT 'INVENTARIO' UNION ALL
  SELECT 'KARDEX'
) m
WHERE r.codigo = 'GERENTE';

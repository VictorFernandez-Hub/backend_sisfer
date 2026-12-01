-- Lo que el cliente entregó en efectivo y el vuelto. Solo se llena cuando el pago es efectivo.
ALTER TABLE venta
  ADD COLUMN monto_recibido DECIMAL(12,2) NULL COMMENT 'Efectivo que entregó el cliente' AFTER tot_total,
  ADD COLUMN vuelto DECIMAL(12,2) NULL COMMENT 'Vuelto entregado' AFTER monto_recibido;

# JMA Montezuma v0.6

- Integración del lector de códigos de barras por cámara con ZXing Embedded. La decodificación ocurre localmente y no requiere Internet.
- Escaneo disponible al registrar productos y durante una venta.
- Un código escaneado durante una venta busca el producto y lo agrega al carrito; si ya está en el carrito, aumenta la cantidad.
- Se mantiene la entrada manual y se documenta el uso de lectores Bluetooth que escriben como teclado.
- Anulación completa y devolución completa de ventas, con autorización administrativa, motivo obligatorio, reversión de existencias y evento de auditoría.
- Migración SQLite a versión 5 para el registro de eventos de ventas.

Pendiente: devoluciones parciales, reportes por período/vendedor/método, cierre y arqueo de caja, aislamiento de múltiples negocios, impresora Bluetooth de 58 mm, rediseño visual integral y pruebas reales en Android.

No se ha compilado ni probado en dispositivo en esta entrega.

<?php
// Router for PHP's built-in server: serve existing files, send the rest to WordPress (pretty permalinks).
$uri = urldecode(parse_url($_SERVER['REQUEST_URI'], PHP_URL_PATH));
$file = __DIR__ . '/www' . $uri;
if ($uri !== '/' && file_exists($file) && !is_dir($file)) { return false; }
if (is_dir($file) && file_exists($file . '/index.php')) { $_SERVER['SCRIPT_NAME'] = rtrim($uri, '/') . '/index.php'; require $file . '/index.php'; return true; }
$_SERVER['SCRIPT_NAME'] = '/index.php';
require __DIR__ . '/www/index.php';

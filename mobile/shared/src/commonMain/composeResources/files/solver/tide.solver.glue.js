// Runs the EJS solver on YouTube's player script. Tide's own file, MIT.
// The player script gets plain objects instead of the page it runs in: in a WebView,
// EJS's `globalThis.location = ...` would otherwise navigate away.
var tideSolve = (function (root) {
  var realFunction = root.Function;
  // JavaScriptCore has no structuredClone outside a page.
  if (typeof root.structuredClone !== "function") {
    root.structuredClone = function (value) { return JSON.parse(JSON.stringify(value)); };
  }
  function sandboxFunction(param, body) {
    var box = {};
    Object.getOwnPropertyNames(root).forEach(function (name) {
      if (/^(Object|Function|Array|Number|String|Boolean|Symbol|Date|Promise|RegExp|.*Error|JSON|Math|Intl|Map|Set|WeakMap|WeakSet|WeakRef|Proxy|Reflect|BigInt|.*Array|ArrayBuffer|DataView|parseFloat|parseInt|isNaN|isFinite|(en|de)codeURI(Component)?|escape|unescape|NaN|Infinity|undefined|URL|URLSearchParams|structuredClone)$/.test(name)) box[name] = root[name];
    });
    box.globalThis = box.window = box.self = box;
    box.XMLHttpRequest = { prototype: {} };
    box.document = Object.create(null);
    box.navigator = Object.create(null);
    box.location = {
      hash: "", host: "www.youtube.com", hostname: "www.youtube.com", href: "https://www.youtube.com/",
      origin: "https://www.youtube.com", password: "", pathname: "/", port: "", protocol: "https:", search: "", username: "",
    };
    var names = ["globalThis", "window", "self", "XMLHttpRequest", "document", "navigator", "location"];
    var run = realFunction.apply(null, names.concat([param, body]));
    return function (result) {
      return run.apply(box, names.map(function (name) { return box[name]; }).concat([result]));
    };
  }
  return function (lib, makeCore, input) {
    try {
      var core = makeCore(function (name) { return (lib.lib || lib)[name]; }, sandboxFunction);
      return JSON.stringify(core.default(input));
    } catch (error) {
      return JSON.stringify({ type: "error", error: String((error && error.message) || error) });
    }
  };
})(globalThis);

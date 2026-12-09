const {merge}=require('../js/inspector-data.js');
const pack=require('../data/inspector-import.json');
exports.withInspector=(path,base)=>merge(path,base,pack);
